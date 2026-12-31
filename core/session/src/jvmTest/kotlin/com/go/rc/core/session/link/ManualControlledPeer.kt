package com.go.rc.core.session.link

import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.rtc.AudioSourceKind
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.CursorSample
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoSenderConfig
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.VideoStartResult
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.handshake.Base64Url
import com.go.rc.core.session.handshake.ControlledEndpoint
import com.go.rc.core.session.handshake.LanPeerTransport
import com.go.rc.core.session.handshake.LocalDevice
import com.go.rc.core.session.handshake.MemorySecretStore
import com.go.rc.core.session.handshake.MemoryTrust
import com.go.rc.core.session.handshake.MultiPeerTransport
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.PeerEnvelope
import com.go.rc.core.session.handshake.PeerHub
import com.go.rc.core.session.handshake.PeerTransport
import com.go.rc.core.signal.DeviceIdStore
import com.go.rc.core.signal.LanAdvertisement
import com.go.rc.core.signal.SignalClient
import com.go.rc.core.signal.ktorSignalTransport
import com.go.rc.core.signal.lanFingerprint
import com.go.rc.core.signal.platformLanNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.LocalTime
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test

/**
 * 手动联调用的被控端（不是自动化测试）：给移动端主控（模拟器、手机）一个不用点桌面界面就能连的对象。
 * 只在设置了环境变量 `GORC_MANUAL_CONTROLLED_SECONDS` 时运行，CI 与平时的 jvmTest 里直接跳过。
 *
 * - 在 21901 端口（环境变量 `GORC_MANUAL_CONTROLLED_PORT` 可改）监听局域网直连（不与正在运行的桌面应用的 21900 冲突），临时密码固定为 [PASSWORD]，自动接受
 *   （确认窗口的自动化替身只存在于测试代码里，应用本身没有这样的开关）；
 * - 推合成测试画面；收到的键鼠只记录不注入（不会动这台电脑的鼠标）；光标绕圈移动，验证主控端的光标绘制；
 * - 经 mDNS 发布（名称“手动联调被控端”），验证主控端的局域网发现；
 * - 设置了 `GORC_MANUAL_SIGNAL`（如 `ws://127.0.0.1:21880`，先 `./gradlew :server:run`）时同时连信令服务器，日志里给出
 *   分配到的设备码，验证经服务器 relay 的路径（Web 主控端的正式路径）；
 * - 剪贴板是假的：每 20 秒“复制”一段新文本发给主控端，主控端发来的只记长度，不碰这台电脑的剪贴板；
 * - 设置了 `GORC_MANUAL_CAPTURE_DENIED=1` 时假装没有屏幕录制权限（推流返回 PERMISSION_DENIED），验证主控端的说明；
 * - 设置了 `GORC_MANUAL_FILES=<文件夹>` 时允许传文件，只给对方看这一个文件夹（ADR-041）；
 * - 事件写到 /tmp/gorc-manual-peer.log。
 *
 * 用法：`GORC_MANUAL_CONTROLLED_SECONDS=600 ./gradlew :core:session:jvmTest --tests '*ManualControlledPeer*'`，
 * 模拟器里连 `10.0.2.2:21901`，密码 [PASSWORD]。
 */
class ManualControlledPeer {
    @Test
    fun serveMobileController() {
        val seconds = System.getenv("GORC_MANUAL_CONTROLLED_SECONDS")?.toLongOrNull() ?: return
        val logFile = File("/tmp/gorc-manual-peer.log").apply { writeText("") }

        fun log(message: String) = logFile.appendText("${LocalTime.now()} $message\n")
        runBlocking(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val crypto = platformCryptoProvider()
            val engine =
                requireNotNull(platformRtcEngine()).let { real ->
                    if (System.getenv("GORC_MANUAL_CAPTURE_DENIED") == "1") CaptureDeniedEngine(real) else real
                }
            val network = requireNotNull(platformLanNetwork())
            val identity = platformIdentityKeyStore(MemorySecretStore())
            val publicKey = identity.publicKey()
            val lan =
                LanPeerTransport(
                    client = null,
                    hello = { LanMessage.Hello(ProtocolVersion.CURRENT, Base64Url.encode(publicKey), NAME, DevicePlatform.MACOS) },
                    scope = scope,
                )
            val signal =
                System.getenv("GORC_MANUAL_SIGNAL")?.let { server ->
                    SignalClient(ktorSignalTransport(), identity, DevicePlatform.MACOS, "manual", MemoryDeviceIdStore(), scope).also {
                        it.start(server)
                        scope.launch { it.deviceId.collect { id -> if (id != null) log("信令服务器分配的设备码 $id") } }
                    }
                }
            val files = System.getenv("GORC_MANUAL_FILES")?.let { FolderStore(File(it).canonicalFile) }
            val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())
            val permanent = Spake2Plus.register(crypto, PERMANENT_PASSWORD.encodeToByteArray())
            val endpoint =
                ControlledEndpoint(
                    hub = PeerHub(MultiPeerTransport(relay = signal?.let(::RelayTransport), lan = lan), scope),
                    crypto = crypto,
                    local = LocalDevice(identity, NAME, DevicePlatform.MACOS) { signal?.deviceId?.value },
                    scope = scope,
                    passwordVerifier = { record },
                    permanentVerifier = { permanent },
                    approval = { request ->
                        // 第一次用密码连上就信任对方：之后可以试主控端的“信任的设备”。只在内存里，重启后失效。
                        log("自动接受：${request.requested}${if (request.canTrust) "，并信任对方" else ""}")
                        Approval(request.requested, trustDevice = request.canTrust)
                    },
                    trust = MemoryTrust(),
                    filesSupported = { files != null },
                )
            endpoint.start()
            val port = network.startServer(System.getenv("GORC_MANUAL_CONTROLLED_PORT")?.toIntOrNull() ?: PORT) { lan.accept(it) }
            log("监听端口 $port，密码 $PASSWORD，固定密码 $PERMANENT_PASSWORD")
            if (port != null) {
                network.advertise(
                    LanAdvertisement(port, NAME, DevicePlatform.MACOS, lanFingerprint(crypto.sha256(publicKey)), deviceId = null),
                )
            }
            scope.launch {
                endpoint.activeSession.collect { session ->
                    session ?: return@collect
                    log("会话开始，授予 ${session.granted}")
                    val link =
                        PeerLink(
                            session,
                            engine,
                            emptyList(),
                            null,
                            scope,
                            VideoSource.TEST_PATTERN,
                            LoggingInjector(::log),
                            local = LocalCapabilities(DevicePlatform.MACOS),
                            clipboard = ScriptedClipboard(::log),
                            // 主控端要声音时给 440 Hz，不去采集这台电脑上正在播放的。
                            audioSource = AudioSourceKind.TONE,
                            cursorReader = CirclingCursor(),
                            fileStore = files,
                        )
                    link.files?.let { transfers ->
                        scope.launch {
                            // 只记数量与状态，不记文件名。
                            transfers.transfers.collect { rows -> log("文件 ${rows.map { "${it.state} ${it.doneBytes}/${it.totalBytes}" }}") }
                        }
                    }
                    scope.launch { link.state.collect { log("连接状态 $it") } }
                    scope.launch { link.capture.collect { log("采集 $it") } }
                    // 主控端（原生或浏览器）回传输层反馈后才有带宽估计。
                    scope.launch {
                        while (link.state.value != LinkState.Closed) {
                            delay(1_000)
                            val target = link.peer.videoSenderState()
                            log(
                                "网络 ${link.peer.networkState()}，编码 ${target?.width}×${target?.height}@${target?.fps} ${target?.bitrateKbps} kbps",
                            )
                        }
                    }
                }
            }
            delay(seconds * 1000)
            network.close()
            scope.cancel()
        }
    }

    /** 只记录收到的输入，不注入本机（按键只记用法码，不记文字内容之外的东西；这是本机测试日志）。 */
    private class LoggingInjector(
        private val log: (String) -> Unit,
    ) : InputInjector {
        override fun hasPermission(request: Boolean) = true

        override fun pointer(
            x: Int,
            y: Int,
            buttons: Int,
        ): Boolean {
            log("指针 $x,$y 按钮 $buttons")
            return true
        }

        override fun wheel(
            deltaX: Int,
            deltaY: Int,
        ): Boolean {
            log("滚轮 $deltaX,$deltaY")
            return true
        }

        override fun key(
            usage: Int,
            pressed: Boolean,
            modifiers: Int,
        ): Boolean {
            log("按键 0x${usage.toString(16)} ${if (pressed) "按下" else "抬起"} 修饰 $modifiers")
            return true
        }

        override fun text(text: String): Boolean {
            log("文字 ${text.length} 个字符")
            return true
        }

        override fun releaseAll() = log("全部抬起")

        override fun setDisplay(displayId: Long) = true
    }

    /** 假装没有屏幕录制权限的引擎：推流总是 PERMISSION_DENIED，其余照常。 */
    private class CaptureDeniedEngine(
        private val real: RtcEngine,
    ) : RtcEngine by real {
        override fun createPeer(
            config: PeerConfig,
            listener: PeerListener,
        ): RtcPeer = CaptureDeniedPeer(real.createPeer(config, listener))

        override fun screenCapturePermission(request: Boolean): Boolean = false
    }

    private class CaptureDeniedPeer(
        private val real: RtcPeer,
    ) : RtcPeer by real {
        override fun startVideoSender(config: VideoSenderConfig): VideoStartResult = VideoStartResult.PERMISSION_DENIED
    }

    /** 经信令服务器 relay 收发对端消息（与应用里 shared 的 SignalPeerTransport 相同）。 */
    private class RelayTransport(
        private val signal: SignalClient,
    ) : PeerTransport {
        override suspend fun send(
            to: PeerAddress,
            message: PeerMessage,
        ): Boolean {
            val target = (to as? PeerAddress.Relay)?.deviceId ?: return false
            return signal.sendRelay(target, message)
        }

        override val incoming: Flow<PeerEnvelope> = signal.relays.map { PeerEnvelope(PeerAddress.Relay(it.from), it.message) }
    }

    private class MemoryDeviceIdStore : DeviceIdStore {
        private val ids = mutableMapOf<String, DeviceId>()

        override suspend fun load(serverKey: String): DeviceId? = ids[serverKey]

        override suspend fun save(
            serverKey: String,
            deviceId: DeviceId,
        ) {
            ids[serverKey] = deviceId
        }
    }

    /** 假剪贴板：每 20 秒换一段文本（像是本机刚复制了它）；写入只记长度。 */
    private class ScriptedClipboard(
        private val log: (String) -> Unit,
    ) : ClipboardAccess {
        private val start = System.nanoTime()

        override fun readText(): String {
            val round = (System.nanoTime() - start) / 20_000_000_000L
            return "GoRC 剪贴板测试 $round"
        }

        override fun writeText(text: String) = log("主控端剪贴板 ${text.length} 个字符")
    }

    /** 绕圈移动的光标，固定一个 12×20 的白底黑边箭头形状。 */
    private class CirclingCursor : CursorReader {
        private val start = System.nanoTime()
        private val shape =
            run {
                val width = 12
                val height = 20
                val pixels = ByteArray(width * height * 4)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        if (x > y * width / height) continue
                        val edge = x == 0 || x == y * width / height || y == height - 1
                        val value = if (edge) 0 else 255
                        val i = (y * width + x) * 4
                        pixels[i] = value.toByte()
                        pixels[i + 1] = value.toByte()
                        pixels[i + 2] = value.toByte()
                        pixels[i + 3] = 255.toByte()
                    }
                }
                byteArrayOf(width.toByte(), 0, height.toByte(), 0, 0, 0, 0, 0) + pixels
            }

        override fun state(displayId: Long): CursorSample {
            val t = (System.nanoTime() - start) / 1e9
            val x = (32768 + 20000 * cos(t)).toInt()
            val y = (32768 + 20000 * sin(t)).toInt()
            return CursorSample(true, x, y, SHAPE_ID)
        }

        override fun shape(shapeId: Long) = if (shapeId == SHAPE_ID) shape else null
    }

    private companion object {
        const val PORT = 21901

        /** 要像临时密码（[com.go.rc.core.crypto.AccessPassword.isTemporary]），否则主控端会当成固定密码。 */
        const val PASSWORD = "test2345"

        /** 固定密码（ADR-046）：用它连上不会被信任，每次都要输。 */
        const val PERMANENT_PASSWORD = "manual-fixed-42"
        const val NAME = "手动联调被控端"
        const val SHAPE_ID = 0x1234_5678L
    }
}
