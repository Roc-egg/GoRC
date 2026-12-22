package com.go.rc.ui.home

import com.go.rc.AppEnvironment
import com.go.rc.ServerConnection
import com.go.rc.core.model.DevicePlatform
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_web_hint_lan
import gorc.shared.generated.resources.home_web_hint_server
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 首页的连接提示（docs/01 §8.1）：只有浏览器需要，且不能建议一条走不通的路。 */
class ConnectHintTest {
    @Test
    fun httpPageAsksForLanAddress() {
        ServerConnection.entries.forEach { connection ->
            assertEquals(Res.string.home_web_hint_lan, connectHint(web(securePage = false), connection))
        }
    }

    @Test
    fun httpsPageAsksForServerUntilConfigured() {
        assertEquals(
            Res.string.home_web_hint_server,
            connectHint(web(securePage = true), ServerConnection.NOT_CONFIGURED),
        )
        assertEquals(Res.string.home_web_hint_server, connectHint(web(securePage = true), ServerConnection.LAN_ONLY))
        assertNull(connectHint(web(securePage = true), ServerConnection.ONLINE))
        assertNull(connectHint(web(securePage = true), ServerConnection.CONNECTING))
    }

    @Test
    fun otherPlatformsShowNothing() {
        DevicePlatform.entries.filter { it != DevicePlatform.WEB }.forEach { platform ->
            assertNull(connectHint(AppEnvironment(platform, directories = null), ServerConnection.NOT_CONFIGURED))
        }
    }

    @Test
    fun insecurePageDoesNotSuggestAnAddress() {
        ServerConnection.entries.forEach { connection ->
            assertNull(connectHint(web(securePage = false).copy(secureContext = false), connection))
        }
    }

    private fun web(securePage: Boolean) = AppEnvironment(DevicePlatform.WEB, directories = null, securePage = securePage)
}
