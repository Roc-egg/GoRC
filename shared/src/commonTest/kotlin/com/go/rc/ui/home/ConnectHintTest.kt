package com.go.rc.ui.home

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
            assertEquals(Res.string.home_web_hint_lan, connectHint(DevicePlatform.WEB, securePage = false, connection))
        }
    }

    @Test
    fun httpsPageAsksForServerUntilConfigured() {
        assertEquals(
            Res.string.home_web_hint_server,
            connectHint(DevicePlatform.WEB, securePage = true, ServerConnection.NOT_CONFIGURED),
        )
        assertEquals(Res.string.home_web_hint_server, connectHint(DevicePlatform.WEB, securePage = true, ServerConnection.LAN_ONLY))
        assertNull(connectHint(DevicePlatform.WEB, securePage = true, ServerConnection.ONLINE))
        assertNull(connectHint(DevicePlatform.WEB, securePage = true, ServerConnection.CONNECTING))
    }

    @Test
    fun otherPlatformsShowNothing() {
        DevicePlatform.entries.filter { it != DevicePlatform.WEB }.forEach { platform ->
            assertNull(connectHint(platform, securePage = false, ServerConnection.NOT_CONFIGURED))
        }
    }
}
