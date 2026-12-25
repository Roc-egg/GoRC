package com.go.rc.data

import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.log.LogSink
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.storage.DocumentStore
import com.go.rc.core.storage.VersionedStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * 本机用密码连上过的设备，[confirmed] 时对方信任本机、可以免密控制它（docs/03 §6.4）。[publicKey] 是认定它的唯一依据，
 * 其余只用来显示与找到它。
 */
@Serializable
data class TrustedHost(
    /** 对方的 Ed25519 身份公钥，base64url。 */
    val publicKey: String,
    /** 身份公钥的指纹，与局域网发现列表里的比对，对方换了 IP 也能找到。 */
    val fingerprint: String,
    val name: String,
    val platform: DevicePlatform,
    val deviceId: DeviceId? = null,
    /** 上次直连用的局域网地址（`host[:port]`）；发现列表里没有它时先试这个。 */
    val lanAddress: String? = null,
    val lastConnectedAtMillis: Long,
    /**
     * 对方上次说过信任本机。为 false 时也先试免密：对方可能在会话结束后才点了信任（ADR-029），被拒绝再问密码。
     * 界面只给 true 的标“免密”。早期记录都是对方确认过的。
     */
    val confirmed: Boolean = true,
)

/** 本机信任的设备：它可以免密控制本机，授权范围见 [reviewed]、[granted]（docs/03 §6.4）。 */
@Serializable
data class TrustedController(
    val publicKey: String,
    val name: String,
    val platform: DevicePlatform,
    /** 用户在确认窗口里看过的权限。 */
    val reviewed: Set<SessionPermission>,
    /** 其中同意授予的。 */
    val granted: Set<SessionPermission>,
    val lastConnectedAtMillis: Long,
)

/** 两个方向互相独立：信任是单向的（ADR-027）。都按最近连接时间从新到旧排列。 */
@Serializable
data class TrustedDevices(
    val hosts: List<TrustedHost> = emptyList(),
    val controllers: List<TrustedController> = emptyList(),
    /**
     * 最近控制过本机、还**没有**信任的设备，供用户事后选择信任（ADR-029）；内容与信任记录相同，但不给任何权限。
     */
    val recentControllers: List<TrustedController> = emptyList(),
)

/**
 * 信任关系的读写，存文档 `trusted-devices`（版本 1）。里面只有公钥与授权范围，没有秘密，不需要安全存储。
 *
 * 写不进存储时保持原状并返回 false：信任关系只在内存里、重启就丢的话，对方会以为还能免密连接。
 */
internal class TrustedDevicesRepository(
    documents: DocumentStore,
    private val logSink: LogSink?,
) {
    private val store =
        VersionedStore(
            store = documents,
            key = KEY,
            serializer = TrustedDevices.serializer(),
            currentVersion = 1,
            default = { TrustedDevices() },
            logSink = logSink,
        )
    private val mutex = Mutex()
    private var loaded = false
    private val mutableDevices = MutableStateFlow(TrustedDevices())

    /** 当前的信任关系；[load] 之前为空。 */
    val devices: StateFlow<TrustedDevices> = mutableDevices.asStateFlow()

    suspend fun load(): TrustedDevices = mutex.withLock { loadLocked() }

    /** 重新读取：iOS 的主应用与广播扩展共用这份记录，另一个进程可能改过（ADR-031）。 */
    suspend fun reload(): TrustedDevices =
        mutex.withLock {
            loaded = false
            loadLocked()
        }

    suspend fun controller(publicKey: String): TrustedController? = load().controllers.firstOrNull { it.publicKey == publicKey }

    suspend fun rememberController(controller: TrustedController): Boolean =
        update { devices ->
            devices.copy(
                controllers = listOf(controller) + devices.controllers.filterNot { it.publicKey == controller.publicKey },
                recentControllers = devices.recentControllers.filterNot { it.publicKey == controller.publicKey },
            )
        }

    /** 记下刚控制过本机的设备；已经信任的不记。只留最近几台。 */
    suspend fun noteRecentController(controller: TrustedController): Boolean =
        update { devices ->
            if (devices.controllers.any { it.publicKey == controller.publicKey }) return@update devices
            val others = devices.recentControllers.filterNot { it.publicKey == controller.publicKey }
            devices.copy(recentControllers = (listOf(controller) + others).take(MAX_RECENT_CONTROLLERS))
        }

    suspend fun removeController(publicKey: String): Boolean =
        update { devices -> devices.copy(controllers = devices.controllers.filterNot { it.publicKey == publicKey }) }

    /**
     * 记下（或更新）信任了本机的设备。这次没有用到的设备码、局域网地址保留上次的；同一设备码换了公钥说明对方重置过身份，
     * 旧记录已经没用，一并去掉。
     */
    suspend fun rememberHost(host: TrustedHost): Boolean =
        update { devices ->
            val previous = devices.hosts.firstOrNull { it.publicKey == host.publicKey }
            val merged =
                host.copy(
                    deviceId = host.deviceId ?: previous?.deviceId,
                    lanAddress = host.lanAddress ?: previous?.lanAddress,
                )
            val others =
                devices.hosts.filterNot { it.publicKey == host.publicKey || (it.deviceId != null && it.deviceId == merged.deviceId) }
            devices.copy(hosts = listOf(merged) + others)
        }

    suspend fun removeHost(publicKey: String): Boolean =
        update { devices -> devices.copy(hosts = devices.hosts.filterNot { it.publicKey == publicKey }) }

    private suspend fun loadLocked(): TrustedDevices {
        if (!loaded) {
            mutableDevices.value = store.load()
            loaded = true
        }
        return mutableDevices.value
    }

    private suspend fun update(transform: (TrustedDevices) -> TrustedDevices): Boolean =
        mutex.withLock {
            // 改动前重新读一遍，免得用旧的内容盖掉另一个进程写下的记录。
            loaded = false
            val current = loadLocked()
            val next = transform(current)
            if (next == current) return@withLock true
            // 文档由更高版本写入时 save 不会落盘（VersionedStore），等同于没能保存。
            if (store.isReadOnly) return@withLock false
            try {
                store.save(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("信任的设备未能保存", e)
                return@withLock false
            }
            mutableDevices.value = next
            true
        }

    @OptIn(ExperimentalTime::class)
    private fun warn(
        message: String,
        throwable: Throwable,
    ) {
        logSink?.write(LogRecord(Clock.System.now().toEpochMilliseconds(), LogLevel.WARN, LOG_TAG, message, throwable))
    }

    companion object {
        const val KEY = "trusted-devices"
        private const val LOG_TAG = "trust"

        /** 只为了事后能选“信任”，不是连接历史。 */
        const val MAX_RECENT_CONTROLLERS = 5
    }
}
