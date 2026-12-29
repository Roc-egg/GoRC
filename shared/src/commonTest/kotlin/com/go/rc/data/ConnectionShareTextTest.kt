package com.go.rc.data

import com.go.rc.core.model.DeviceId
import com.go.rc.core.signal.LanAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectionShareTextTest {
    private val deviceId = DeviceId.fromBody("12345678")

    /** 与 strings.xml 的 share_* 文案一致（中文界面复制的样子）。 */
    @Test
    fun parsesChineseShareText() {
        val text =
            ConnectionShareText.format(
                "【Go远程】远程协助连接信息",
                "设备码：${deviceId.formatted()}",
                "局域网地址：192.168.1.10",
                "临时密码：k7m2p9qx",
            )
        assertEquals(ConnectionShare(deviceId, LanAddress("192.168.1.10"), "k7m2p9qx"), ConnectionShareText.parse(text))
    }

    /** 英文界面复制的文字：Windows 换行、非默认端口、没有设备码（仅局域网模式）。 */
    @Test
    fun parsesEnglishShareTextWithoutDeviceId() {
        val text = "[GoRC] Remote assistance\r\nLAN address: 10.0.0.5:30000\r\nTemporary password: k7m2p9qx\r\n"
        assertEquals(ConnectionShare(null, LanAddress("10.0.0.5", 30000), "k7m2p9qx"), ConnectionShareText.parse(text))
    }

    @Test
    fun toleratesHandEditedText() {
        // 聊天软件里手打的：半角冒号、多余空格、标签里有空格、只有设备码和密码。
        val text = "我的远程\n设备码:  ${deviceId.formatted().replace(" ", "")}\n 密码 : k7m2p9qx "
        assertEquals(ConnectionShare(deviceId, null, "k7m2p9qx"), ConnectionShareText.parse(text))
    }

    /** 单行输入框可能把粘贴的几行拼成一行：没有换行也要认得出。 */
    @Test
    fun parsesTextWhoseLineBreaksWereRemoved() {
        val zh = "【Go远程】远程协助连接信息设备码：${deviceId.formatted()}局域网地址：192.168.1.10临时密码：k7m2p9qx"
        assertEquals(ConnectionShare(deviceId, LanAddress("192.168.1.10"), "k7m2p9qx"), ConnectionShareText.parse(zh))
        val en = "[GoRC] Remote assistance Device ID: ${deviceId.formatted()} LAN address: 192.168.1.10:30000 Temporary password: k7m2p9qx"
        assertEquals(ConnectionShare(deviceId, LanAddress("192.168.1.10", 30000), "k7m2p9qx"), ConnectionShareText.parse(en))
    }

    /** 公共服务器（ADR-040）：带不带换行都认得出，也不能让密码把后面的字吃进去。 */
    @Test
    fun readsWhichPublicServersTheOtherSideUses() {
        val lines =
            listOf(
                "【Go远程】远程协助连接信息",
                "设备码：${deviceId.formatted()}",
                "局域网地址：192.168.1.10",
                "临时密码：k7m2p9qx",
                "公共服务器：EMQX / Eclipse Mosquitto",
            )
        val text = ConnectionShareText.format(lines[0], lines[1], lines[2], lines[3], lines[4])
        val expected = ConnectionShare(deviceId, LanAddress("192.168.1.10"), "k7m2p9qx", setOf("emqx", "mosquitto"))
        assertEquals(expected, ConnectionShareText.parse(text))
        assertEquals(expected, ConnectionShareText.parse(text.replace("\n", "")))
        val en = "Device ID: ${deviceId.formatted()}\nPublic servers: hivemq, 没听说过的\nTemporary password: k7m2p9qx"
        assertEquals(ConnectionShare(deviceId, null, "k7m2p9qx", setOf("hivemq")), ConnectionShareText.parse(en))
    }

    @Test
    fun ignoresTextWithoutTarget() {
        assertNull(ConnectionShareText.parse("临时密码：k7m2p9qx"))
        assertNull(ConnectionShareText.parse("今天下午三点开会"))
        // 地址是公网的、设备码校验不过的都不算。
        assertNull(ConnectionShareText.parse("局域网地址：8.8.8.8\n设备码：123 456 780"))
    }
}
