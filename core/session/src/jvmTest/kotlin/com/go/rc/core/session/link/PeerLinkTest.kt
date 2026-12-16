package com.go.rc.core.session.link

import com.go.rc.core.model.ConnectionPath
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 主路径（ADR-023 P1/P2）在一个进程里走一遍：握手 → 经 Sealed 交换 SDP 与候选 → WebRTC 建链 → DTLS 指纹核对 →
 * 被控端推合成画面 → 主控端解码。只绑 127.0.0.1（本机 TUN 代理会让主机候选互不相通），不需要屏幕录制权限。
 */
class PeerLinkTest {
    @Test
    fun linkConnectsOverSealedSignalingAndDeliversVideo() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!

            val controlledLink = PeerLink(controlled, engine, emptyList(), LOOPBACK, env.scope, VideoSource.TEST_PATTERN)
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

            session.close()
            assertEquals(CloseReason.REMOTE_HANGUP, withTimeout(5_000) { controlled.ended.first { it != null } })
            withTimeout(5_000) { controllerLink.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    @Test
    fun fingerprintParsingIsCaseAndWhitespaceInsensitive() {
        val sdp = "v=0\r\na=fingerprint:sha-256 AB:CD:EF\r\nm=application 9\r\na=fingerprint:SHA-256  ab:cd:ef\r\n"
        assertEquals(setOf("sha-256 ab:cd:ef"), sdpFingerprints(sdp))
        assertEquals("sha-256 ab:cd:ef", normalizeFingerprint(" sha-256 AB:CD:EF "))
        assertEquals(2, sdpFingerprints("a=fingerprint:sha-256 AA\na=fingerprint:sha-256 BB").size)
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
