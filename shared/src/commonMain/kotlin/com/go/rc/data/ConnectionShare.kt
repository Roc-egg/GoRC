package com.go.rc.data

import com.go.rc.core.model.DeviceId
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.PublicServers

/** 一段连接信息里认出的内容：至少有设备码或局域网地址之一。 */
internal data class ConnectionShare(
    val deviceId: DeviceId?,
    val lanAddress: LanAddress?,
    val password: String?,
    /** 对方用哪些公共服务器牵线，为它们的 id（ADR-040）；本机至少要选其中一个。 */
    val publicServers: Set<String> = emptySet(),
)

/**
 * 首页“复制连接信息”的文字（docs/01 §8.1）：
 *
 * ```text
 * 【Go远程】远程协助连接信息
 * 设备码：123 456 789
 * 局域网地址：192.168.1.10
 * 公共服务器：EMQX、HiveMQ
 * 临时密码：k7m2p9qx
 * ```
 *
 * 复制用当前界面语言的文案（strings.xml 的 share_*）；[parse] 两种语言的标签都认、全角半角冒号都认，
 * 因为发信息的人和收信息的人界面语言可能不同。
 */
internal object ConnectionShareText {
    // 按“标签 + 冒号 + 值”在整段文字里找，不依赖换行：单行输入框可能把粘贴的几行拼成一行，聊天软件也可能改动换行。
    // 每个值的写法都有明确的结束位置（数字与空格、IPv4 或 .local 主机名、不含空白的密码），拼在一起也能分开。
    private val deviceIdPattern = Regex("""(?:设备码|device\s*id)\s*[:：]\s*([0-9][0-9 ]{7,13}[0-9])""", RegexOption.IGNORE_CASE)
    private val addressPattern =
        Regex(
            """(?:局域网地址|lan\s*address)\s*[:：]\s*([0-9]{1,3}(?:\.[0-9]{1,3}){3}(?::[0-9]{1,5})?|[a-z0-9-]+\.local(?::[0-9]{1,5})?)""",
            RegexOption.IGNORE_CASE,
        )

    // “临时密码”写在“密码”前面：交替按从左到右尝试，先认出更长的标签。
    private val passwordPattern = Regex("""(?:临时密码|密码|temporary\s*password|password)\s*[:：]\s*(\S{1,64})(?!\S)""", RegexOption.IGNORE_CASE)

    private val publicPattern = Regex("""(?:公共服务器|public\s*servers?)\s*[:：]""", RegexOption.IGNORE_CASE)

    /** 从一段文字里认出连接信息；既没有设备码也没有局域网地址时返回 null。 */
    fun parse(text: String): ConnectionShare? {
        val deviceId = deviceIdPattern.findAll(text).firstNotNullOfOrNull { DeviceId.parse(it.groupValues[1].filter(Char::isDigit)) }
        val address = addressPattern.findAll(text).firstNotNullOfOrNull { LanAddress.parse(it.groupValues[1]) }
        if (deviceId == null && address == null) return null
        val password = passwordPattern.find(text)?.groupValues?.get(1)
        return ConnectionShare(deviceId, address, password, publicServers(text))
    }

    /** 标签之后到下一个冒号为止出现了哪些服务器的名称：分隔符、顺序、有没有换行都不影响。 */
    private fun publicServers(text: String): Set<String> {
        val start = publicPattern.find(text)?.range?.last ?: return emptySet()
        val names = text.substring(start + 1).substringBefore(':').substringBefore('：')
        return PublicServers.meeting
            .filter { names.contains(it.name, ignoreCase = true) }
            .map { it.id }
            .toSet()
    }

    /**
     * 由各行文案拼出复制的文字；没有的行（null）省略。密码放在最后：换行被去掉时，它后面不能再有别的字，
     * 否则认不出密码到哪里结束。
     */
    fun format(
        title: String,
        deviceIdLine: String?,
        addressLine: String?,
        passwordLine: String,
        publicLine: String? = null,
    ): String = listOfNotNull(title, deviceIdLine, addressLine, publicLine, passwordLine).joinToString("\n")
}
