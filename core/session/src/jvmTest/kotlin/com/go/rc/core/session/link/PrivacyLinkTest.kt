package com.go.rc.core.session.link

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.ControlMessage.PrivacyState
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.realTimeHandshakeTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** 隐私屏的状态与临时开关经控制通道来回（ADR-034）。 */
class PrivacyLinkTest {
    private class FakePrivacy : PrivacyControl {
        override val state = MutableStateFlow(PrivacyState(available = true, active = true))
        val requests: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())

        override fun request(on: Boolean) {
            requests += on
            state.value = state.value.copy(active = on)
        }
    }

    @Test
    fun controllerSeesAndTogglesThePrivacyScreen() =
        connected(setOf(SessionPermission.CONTROL_INPUT)) { controller, controlled, privacy ->
            withTimeout(5_000) { controller.remotePrivacy.first { it == PrivacyState(available = true, active = true) } }
            assertNull(controlled.remotePrivacy.value, "被控端不接收状态")
            controller.setPrivacyScreen(false)
            withTimeout(5_000) { controller.remotePrivacy.first { it == PrivacyState(available = true, active = false) } }
            controlled.setPrivacyScreen(true) // 只有主控端能发
            delay(300)
            assertEquals(listOf(false), privacy.requests.toList())
        }

    /** 只能查看的一方不能改变对方屏幕上显示什么。 */
    @Test
    fun viewOnlyControllerCannotToggle() =
        connected(setOf(SessionPermission.VIEW_SCREEN)) { controller, _, privacy ->
            withTimeout(5_000) { controller.remotePrivacy.first { it != null } }
            controller.setPrivacyScreen(false)
            delay(500)
            assertEquals(emptyList(), privacy.requests.toList())
        }

    private fun connected(
        permissions: Set<SessionPermission>,
        block: suspend (controller: PeerLink, controlled: PeerLink, privacy: FakePrivacy) -> Unit,
    ) = realTimeHandshakeTest { env ->
        val engine = rtcEngine() ?: return@realTimeHandshakeTest
        val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, permissions)).session
        val secure = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
        val privacy = FakePrivacy()
        val controlled =
            PeerLink(
                secure,
                engine,
                emptyList(),
                LOOPBACK,
                env.scope,
                VideoSource.TEST_PATTERN,
                RecordingInjector(),
                LocalCapabilities(DevicePlatform.MACOS),
                privacy = privacy,
            )
        val controller = PeerLink(session, engine, emptyList(), LOOPBACK, env.scope, local = LocalCapabilities(DevicePlatform.WINDOWS))
        withTimeout(15_000) { controller.state.first { it is LinkState.Connected } }
        block(controller, controlled, privacy)
        session.close()
        withTimeout(5_000) { controlled.state.first { it == LinkState.Closed } }
    }
}
