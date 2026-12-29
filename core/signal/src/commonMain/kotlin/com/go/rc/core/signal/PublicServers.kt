package com.go.rc.core.signal

/** 公共服务器大致在哪里：离得近的快，也关系到数据经过哪里，列表里要让用户看到。 */
enum class PublicRegion { CHINA, EUROPE, GLOBAL }

/** 列表里的一个第三方公共服务器。[id] 存进设置，也写进复制的连接信息，发布后不能改。 */
sealed interface PublicServer {
    val id: String

    /** 提供者的名称，两种界面语言都用原名。 */
    val name: String
    val region: PublicRegion
}

/**
 * 牵线用的公共 MQTT 服务器。[endpoints] 都指向同一个服务，按顺序尝试：有的网络只解析得了、连得上其中一个名字。
 */
data class PublicMeetingServer(
    override val id: String,
    override val name: String,
    override val region: PublicRegion,
    val endpoints: List<String>,
) : PublicServer

/** 查询公网地址用的公共 STUN 服务器。 */
data class PublicStunServer(
    override val id: String,
    override val name: String,
    override val region: PublicRegion,
    val address: String,
) : PublicServer {
    val url: String get() = "stun:$address"
}

/**
 * 可以选用的第三方公共服务器（ADR-040）。都是免费开放、主要供测试的服务，不归本项目管，可能限流或关闭；
 * 用户不勾选就不会连接。增减随版本发布，已有的 id 不能改作他用。
 */
object PublicServers {
    val meeting: List<PublicMeetingServer> =
        listOf(
            PublicMeetingServer("emqx", "EMQX", PublicRegion.GLOBAL, listOf("wss://broker.emqx.io:8084/mqtt")),
            PublicMeetingServer(
                "hivemq",
                "HiveMQ",
                PublicRegion.EUROPE,
                // 两个名字是同一个服务。官方文档写的是后一个，但它在中国大陆的部分网络上解析不到正确的地址。
                listOf("wss://mqtt-dashboard.com:8884/mqtt", "wss://broker.hivemq.com:8884/mqtt"),
            ),
            PublicMeetingServer("mosquitto", "Eclipse Mosquitto", PublicRegion.EUROPE, listOf("wss://test.mosquitto.org:8081/mqtt")),
        )

    val stun: List<PublicStunServer> =
        listOf(
            PublicStunServer("bilibili", "bilibili", PublicRegion.CHINA, "stun.chat.bilibili.com:3478"),
            PublicStunServer("cloudflare", "Cloudflare", PublicRegion.GLOBAL, "stun.cloudflare.com:3478"),
            PublicStunServer("twilio", "Twilio", PublicRegion.GLOBAL, "global.stun.twilio.com:3478"),
            PublicStunServer("google", "Google", PublicRegion.GLOBAL, "stun.l.google.com:19302"),
            PublicStunServer("nextcloud", "Nextcloud", PublicRegion.EUROPE, "stun.nextcloud.com:3478"),
        )

    /** 勾选第一个牵线服务器时顺带勾上的 STUN：没有它就查不到公网地址，跨网络几乎连不上。国内外各一个。 */
    val suggestedStun: Set<String> = setOf("bilibili", "cloudflare")

    /** 设置里存的 id 对应的服务器；以后的版本去掉了的忽略。 */
    fun meeting(ids: Set<String>): List<PublicMeetingServer> = meeting.filter { it.id in ids }

    fun stun(ids: Set<String>): List<PublicStunServer> = stun.filter { it.id in ids }
}
