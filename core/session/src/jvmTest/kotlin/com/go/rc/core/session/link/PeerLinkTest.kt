package com.go.rc.core.session.link

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.realTimeHandshakeTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 主路径（ADR-023 P1/P2）在一个进程里走一遍：握手 → 经 Sealed 交换 SDP 与候选 → WebRTC 建链 → DTLS 指纹核对 →
 * 被控端推合成画面 → 主控端解码 → 主控端发键鼠、被控端收到（P3）。只绑 127.0.0.1（本机 TUN 代理会让主机候选互不相通），不需要屏幕录制权限。
 */
class PeerLinkTest {
    @Test
    fun linkConnectsOverSealedSignalingAndDeliversVideo() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!

            val injector = RecordingInjector()
            val controlledLink = PeerLink(controlled, engine, emptyList(), LOOPBACK, env.scope, VideoSource.TEST_PATTERN, injector)
            val controllerLink = PeerLink(session, engine, emptyList(), LOOPBACK, env.scope)

            val connected = withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            withTimeout(15_000) { controlledLink.state.first { it is LinkState.Connected } }
            assertTrue(assertIs<LinkState.Connected>(connected).path in setOf(null, ConnectionPath.LAN_DIRECT))

            when (controlledLink.capture.value) {
                // 有视频实现的平台（macOS）：主控端应解出画面。
                CaptureStatus.STREAMING -> {
                    withTimeout(10_000) {
                        while (controllerLink.peer.videoStats().framesDecoded == 0L) delay(50)
                    }
                }

                CaptureStatus.UNSUPPORTED -> {
                    println("本平台还没有视频实现，只验证建链")
                }

                else -> {
                    fail("合成画面不需要权限，采集状态不应是 ${controlledLink.capture.value}")
                }
            }

            // 输入（P3）：会话授予了 control，主控端的键鼠经 gorc-input 到达被控端的注入器。
            assertEquals(InputStatus.READY, controlledLink.inputStatus.value)
            val input = assertNotNull(controllerLink.input)
            input.pointerButton(PointerButton.LEFT, pressed = true, x = 100, y = 200)
            input.key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            input.key(usage = 0x04, pressed = false, repeat = false, modifiers = 0)
            withTimeout(5_000) { while (injector.events.size < 3) delay(20) }
            assertEquals(listOf("pointer 100,200 1", "key 4 true 0", "key 4 false 0"), injector.events.take(3))

            session.close()
            assertEquals(CloseReason.REMOTE_HANGUP, withTimeout(5_000) { controlled.ended.first { it != null } })
            withTimeout(5_000) { controllerLink.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
            // 会话结束时抬起仍按着的按钮（左键还按着）。
            assertTrue("releaseAll" in injector.events)
        }

    @Test
    fun fingerprintParsingIsCaseAndWhitespaceInsensitive() {
        val sdp = "v=0\r\na=fingerprint:sha-256 AB:CD:EF\r\nm=application 9\r\na=fingerprint:SHA-256  ab:cd:ef\r\n"
        assertEquals(setOf("sha-256 ab:cd:ef"), sdpFingerprints(sdp))
        assertEquals("sha-256 ab:cd:ef", normalizeFingerprint(" sha-256 AB:CD:EF "))
        assertEquals(2, sdpFingerprints("a=fingerprint:sha-256 AA\na=fingerprint:sha-256 BB").size)
    }

    @Test
    fun pointerSequenceComparisonWrapsAround() {
        assertTrue(isNewer(1, 0))
        assertTrue(isNewer(0, 0xFFFF))
        assertTrue(!isNewer(5, 5))
        assertTrue(!isNewer(0xFFFF, 0))
    }

    @Test
    fun textSplitsOnCharacterBoundaries() {
        assertEquals(listOf("ab", "c"), splitUtf8("abc", 2))
        // 中文 3 字节、表情 4 字节（代理对不拆开）。
        assertEquals(listOf("中", "😀", "a"), splitUtf8("中😀a", 4))
        assertEquals(emptyList(), splitUtf8("", 4))
    }

    /** 记录注入事件的假注入器：测试不弹系统授权、不动真实键鼠。回调来自引擎线程，用同步列表。 */
    private class RecordingInjector : InputInjector {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun hasPermission(request: Boolean) = true

        override fun pointer(
            x: Int,
            y: Int,
            buttons: Int,
        ) = events.add("pointer $x,$y $buttons")

        override fun wheel(
            deltaX: Int,
            deltaY: Int,
        ) = events.add("wheel $deltaX,$deltaY")

        override fun key(
            usage: Int,
            pressed: Boolean,
            modifiers: Int,
        ) = events.add("key $usage $pressed $modifiers")

        override fun text(text: String) = events.add("text")

        override fun releaseAll() {
            events.add("releaseAll")
        }
    }

    private fun rtcEngine(): RtcEngine? {
        val path = System.getProperty("gorc.engine.library").orEmpty()
        if (path.isNotEmpty() && File(path).isFile) return platformRtcEngine()
        if (System.getProperty("gorc.engine.required").toBoolean()) fail("要求运行引擎测试，但找不到 $path")
        println("跳过主路径测试：本机未构建引擎（$path）")
        return null
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
