package com.go.rc.core.signal

import com.go.rc.core.log.Logger
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * 在一块网卡上浏览局域网里的被控端（docs/02 §5.4）：定期组播查询 `_gorc._tcp`，收集应答。[run] 一直阻塞到 [close]。
 *
 * 不用 JmDNS 浏览：它只在开始时查询，续期时又带着“已知答案”，对方就不回答。Android 的 PTR 有效期 75 分钟、地址与端口只有
 * 2 分钟，后者过期后设备被移除；再次收到应答时 PTR 还在缓存里，JmDNS 认为早就通知过，设备从此不再出现（ADR-029）。
 * 这里每次查询都不带已知答案，对方每次都给出完整的记录，是否还在就看最近有没有回答。
 */
internal class MdnsBrowser(
    address: InetAddress,
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private val log = Logger("lan")
    private val tracker = MdnsTracker()

    // 与 JmDNS、系统自己的 mDNS 服务共用 5353 端口（MulticastSocket 默认允许重用）；组播包每个套接字都收得到。
    private val socket =
        MulticastSocket(MDNS_PORT).apply {
            val network = NetworkInterface.getByInetAddress(address)
            networkInterface = network
            timeToLive = MDNS_TTL
            soTimeout = RECEIVE_TIMEOUT_MILLIS
            joinGroup(InetSocketAddress(MDNS_GROUP, MDNS_PORT), network)
        }

    val devices: List<LanDevice> get() = tracker.devices

    fun run() {
        val buffer = ByteArray(MAX_PACKET_BYTES)
        val query = MdnsCodec.query()
        val started = System.nanoTime()

        fun now() = (System.nanoTime() - started) / 1_000_000
        var queries = 0
        var nextQuery = 0L
        var sendFailed = false
        while (!socket.isClosed) {
            try {
                if (now() >= nextQuery) {
                    nextQuery = now() + (QUERY_BACKOFF_MILLIS.getOrNull(queries++) ?: QUERY_INTERVAL_MILLIS)
                    try {
                        socket.send(DatagramPacket(query, query.size, MDNS_GROUP, MDNS_PORT))
                        sendFailed = false
                    } catch (e: IOException) {
                        // 断网、休眠唤醒时会连续失败，只记第一次。
                        if (!sendFailed && !socket.isClosed) log.w(e) { "局域网查询发送失败" }
                        sendFailed = true
                    }
                }
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                // 只认局域网来源：组播一般出不了本网段，但单播可以直接发到这个端口。
                val source = packet.address
                if (source.isSiteLocalAddress && tracker.onPacket(buffer, packet.length, source.hostAddress, now())) onChanged()
            } catch (_: SocketTimeoutException) {
                // 没有包：往下检查过期。
            } catch (e: IOException) {
                if (socket.isClosed) return
                log.w(e) { "局域网查询接收失败" }
                Thread.sleep(RECEIVE_TIMEOUT_MILLIS.toLong())
            }
            if (tracker.expire(now())) onChanged()
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val MDNS_PORT = 5353
        val MDNS_GROUP: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))

        /** RFC 6762 §11：mDNS 包的 IP TTL 为 255。 */
        const val MDNS_TTL = 255
        const val RECEIVE_TIMEOUT_MILLIS = 1_000
        const val MAX_PACKET_BYTES = 9_000

        /** 刚开始多问几次：Wi-Fi 上组播没有重传，头一两个包丢了也能很快发现。 */
        val QUERY_BACKOFF_MILLIS = listOf(1_000L, 2_000L, 4_000L)
        const val QUERY_INTERVAL_MILLIS = 10_000L
    }
}

/** 按收到的应答维护当前在线的设备；不碰网络，便于测试。收包在一个线程上，[devices] 可以从别的线程读。 */
internal class MdnsTracker {
    private class Entry(
        val device: LanDevice,
        var seenAt: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Volatile
    var devices: List<LanDevice> = emptyList()
        private set

    /** 处理一个包，返回设备列表是否变化；不是应答、与本服务无关或格式不对的包忽略。 */
    fun onPacket(
        bytes: ByteArray,
        length: Int,
        source: String,
        now: Long,
    ): Boolean {
        val services = MdnsCodec.parse(bytes, length) ?: return false
        services.forEach { service ->
            if (service.leaving) {
                entries.remove(service.name)
                return@forEach
            }
            // 对方有多块网卡时会列出多个地址，它用来应答的那个本机一定到得了。
            val host = if (source in service.addresses) source else service.addresses.firstOrNull()
            val device = if (host != null && service.port != null) LanTxt.decode(service.txt, host, service.port) else null
            val known = entries[service.name]
            when {
                device == null -> known?.seenAt = now
                known?.device == device -> known.seenAt = now
                known != null || entries.size < MAX_DEVICES -> entries[service.name] = Entry(device, now)
            }
        }
        return publish()
    }

    /** 去掉很久没有应答的设备（被强制结束、断网，来不及通知下线），返回列表是否变化。 */
    fun expire(now: Long): Boolean {
        entries.values.removeAll { now - it.seenAt > EXPIRE_MILLIS }
        return publish()
    }

    private fun publish(): Boolean {
        val next = entries.values.map { it.device }
        if (next == devices) return false
        devices = next
        return true
    }

    companion object {
        /** 每 10 秒查询一次，连续三次没有应答才算离开：手机熄屏时偶尔会漏掉组播包。 */
        const val EXPIRE_MILLIS = 35_000L

        /** 列表上限：局域网里有人伪造大量应答时不会无限占内存。 */
        const val MAX_DEVICES = 100
    }
}

/** 一个包里关于某个服务实例的内容；记录不全时 [port]、[txt]、[addresses] 为空。 */
internal class MdnsService(
    val name: String,
    /** 对方通知下线（TTL 为 0）。 */
    val leaving: Boolean,
    val port: Int?,
    val txt: Map<String, String>,
    val addresses: List<String>,
)

/** mDNS 报文（RFC 1035 §4、RFC 6762）里用得到的部分：一条 PTR 查询，以及应答中的 PTR、SRV、TXT、A 记录。 */
internal object MdnsCodec {
    private val SERVICE = LanTxt.SERVICE_TYPE.trimEnd('.').split('.')
    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
    private const val CLASS_IN = 1
    private const val HEADER_BYTES = 12
    private const val FLAG_RESPONSE = 0x8000

    /** 一个包里最多看这么多条记录、一个名称最多这么多段：都远超正常大小，用来挡住伪造的包。 */
    private const val MAX_RECORDS = 200
    private const val MAX_LABELS = 32

    /** 查询 `_gorc._tcp.local` 的全部实例，不带已知答案。 */
    fun query(): ByteArray {
        val name = SERVICE.fold(ByteArray(0)) { out, label -> out + label.length.toByte() + label.encodeToByteArray() }
        val header = ByteArray(HEADER_BYTES).also { it[5] = 1 }
        return header + name + byteArrayOf(0, 0, TYPE_PTR.toByte(), 0, CLASS_IN.toByte())
    }

    /** 包里提到的本服务实例；不是应答或格式不对时返回 null。内容来自网络，任何越界都按格式不对处理。 */
    fun parse(
        bytes: ByteArray,
        length: Int,
    ): List<MdnsService>? =
        try {
            Reader(bytes, length).services()
        } catch (_: IndexOutOfBoundsException) {
            null
        }

    private class Record(
        val name: List<String>,
        val ttl: Long,
        val port: Int = 0,
        val target: List<String> = emptyList(),
        val txt: Map<String, String> = emptyMap(),
        val address: String = "",
    )

    private class Reader(
        private val bytes: ByteArray,
        private val length: Int,
    ) {
        private var position = 0

        fun services(): List<MdnsService>? {
            position = 2
            if (u16() and FLAG_RESPONSE == 0) return null
            val questions = u16()
            val records = u16() + u16() + u16()
            if (questions > MAX_RECORDS || records > MAX_RECORDS) return null
            repeat(questions) {
                name()
                position += 4
            }
            val found = Array(4) { mutableListOf<Record>() }
            repeat(records) { record(found) }
            val (pointers, servers, texts, hosts) = found
            // 有的应答只带 SRV、TXT（对方主动更新），所以两种记录都算提到了这个实例。
            return (pointers.map { it.target to it.ttl } + servers.map { it.name to it.ttl })
                .filter { (name, _) -> name.size == SERVICE.size + 1 && name.drop(1).sameAs(SERVICE) }
                .groupBy({ it.first }, { it.second })
                .map { (name, ttls) ->
                    val server = servers.firstOrNull { it.name.sameAs(name) && it.ttl > 0 }
                    MdnsService(
                        name = name.first(),
                        leaving = ttls.any { it == 0L },
                        port = server?.port,
                        txt = texts.firstOrNull { it.name.sameAs(name) }?.txt.orEmpty(),
                        addresses = server?.let { srv -> hosts.filter { it.name.sameAs(srv.target) }.map { it.address } }.orEmpty(),
                    )
                }
        }

        private fun record(found: Array<MutableList<Record>>) {
            val name = name()
            val type = u16()
            u16() // 类别：最高位是“刷新缓存”标记，用不到。
            val ttl = (u16().toLong() shl 16) or u16().toLong()
            val size = u16()
            val end = position + size
            if (end > length) throw IndexOutOfBoundsException()
            when (type) {
                TYPE_PTR -> {
                    if (name.sameAs(SERVICE)) found[0] += Record(name, ttl, target = name())
                }

                TYPE_SRV -> {
                    position += 4 // 优先级与权重
                    val port = u16()
                    found[1] += Record(name, ttl, port = port, target = name())
                }

                TYPE_TXT -> {
                    found[2] += Record(name, ttl, txt = text(end))
                }

                TYPE_A -> {
                    if (size == 4) found[3] += Record(name, ttl, address = List(4) { u8() }.joinToString("."))
                }
            }
            position = end
        }

        private fun text(end: Int): Map<String, String> {
            val entries = mutableMapOf<String, String>()
            while (position < end) {
                val size = u8()
                if (position + size > end) throw IndexOutOfBoundsException()
                val entry = bytes.decodeToString(position, position + size)
                position += size
                if ('=' in entry) entries.getOrPut(entry.substringBefore('=')) { entry.substringAfter('=') }
            }
            return entries
        }

        /** 读一个名称，跟随压缩指针；指针只能往前指，不会死循环。 */
        private fun name(): List<String> {
            val labels = mutableListOf<String>()
            var at = position
            var resume = -1
            while (true) {
                val size = byteAt(at)
                when {
                    size == 0 -> {
                        position = if (resume >= 0) resume else at + 1
                        return labels
                    }

                    size and 0xC0 == 0xC0 -> {
                        val next = ((size and 0x3F) shl 8) or byteAt(at + 1)
                        if (resume < 0) resume = at + 2
                        if (next >= at) throw IndexOutOfBoundsException()
                        at = next
                    }

                    else -> {
                        if (size > 63 || at + 1 + size > length || labels.size >= MAX_LABELS) throw IndexOutOfBoundsException()
                        labels += bytes.decodeToString(at + 1, at + 1 + size)
                        at += 1 + size
                    }
                }
            }
        }

        private fun byteAt(index: Int): Int {
            if (index !in 0 until length) throw IndexOutOfBoundsException()
            return bytes[index].toInt() and 0xFF
        }

        private fun u8(): Int = byteAt(position++)

        private fun u16(): Int = (u8() shl 8) or u8()
    }

    private fun List<String>.sameAs(other: List<String>): Boolean =
        size == other.size && indices.all { this[it].equals(other[it], ignoreCase = true) }
}
