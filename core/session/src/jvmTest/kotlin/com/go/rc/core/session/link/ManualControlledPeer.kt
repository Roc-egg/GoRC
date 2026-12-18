package com.go.rc.core.session.link

import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.CursorSample
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.handshake.Base64Url
import com.go.rc.core.session.handshake.ControlledEndpoint
import com.go.rc.core.session.handshake.LanPeerTransport
import com.go.rc.core.session.handshake.LocalDevice
import com.go.rc.core.session.handshake.MemorySecretStore
import com.go.rc.core.session.handshake.MultiPeerTransport
import com.go.rc.core.session.handshake.PeerHub
import com.go.rc.core.signal.LanAdvertisement
import com.go.rc.core.signal.lanFingerprint
import com.go.rc.core.signal.platformLanNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 * - 剪贴板是假的：每 20 秒“复制”一段新文本发给主控端，主控端发来的只记长度，不碰这台电脑的剪贴板；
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
            val engine = requireNotNull(platformRtcEngine())
            val network = requireNotNull(platformLanNetwork())
            val identity = platformIdentityKeyStore(MemorySecretStore())
            val publicKey = identity.publicKey()
            val lan =
                LanPeerTransport(
                    client = null,
                    hello = { LanMessage.Hello(ProtocolVersion.CURRENT, Base64Url.encode(publicKey), NAME, DevicePlatform.MACOS) },
                    scope = scope,
                )
            val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())
            val endpoint =
                ControlledEndpoint(
                    hub = PeerHub(MultiPeerTransport(relay = null, lan = lan), scope),
                    crypto = crypto,
                    local = LocalDevice(identity, NAME, DevicePlatform.MACOS) { null },
                    scope = scope,
                    passwordVerifier = { record },
                    approval = { request ->
                        log("自动接受：${request.requested}")
                        request.requested
                    },
                )
            endpoint.start()
            val port = network.startServer(System.getenv("GORC_MANUAL_CONTROLLED_PORT")?.toIntOrNull() ?: PORT) { lan.accept(it) }
            log("监听端口 $port，密码 $PASSWORD")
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
                            cursorReader = CirclingCursor(),
                        )
                    scope.launch { link.state.collect { log("连接状态 $it") } }
                    scope.launch { link.capture.collect { log("采集 $it") } }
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
        const val PASSWORD = "manual42"
        const val NAME = "手动联调被控端"
        const val SHAPE_ID = 0x1234_5678L
    }
}
