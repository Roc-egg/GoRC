package com.go.rc

import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode

/**
 * 用户设置（docs/01-product-design.md §8.5）。
 *
 * 目前只保存在内存里；B1 批次接入持久化存储后由数据层读写。
 */
data class AppSettings(
    val qualityMode: QualityMode = QualityMode.AUTO,
    val maxFps: Int = FrameRateLimit.DEFAULT,
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    /**
     * 自定义信令服务器地址；空串表示使用内置的官方公共服务器 [BuildInfo.DEFAULT_SIGNAL_SERVER]（ADR-020）。
     * 内置地址也为空（官方域名未定）时，客户端没有可用的信令服务器，只能局域网直连。
     */
    val signalServer: String = "",
    /** 自定义 TURN 中继地址；空串表示使用信令服务器下发的中继。可以只自建中继、继续使用官方信令（ADR-020）。 */
    val relayServer: String = "",
    /** 自建中继的长期凭据（coturn `user=` 配置）；B1 起由安全存储保存，不明文落盘。 */
    val relayUsername: String = "",
    val relayCredential: String = "",
    val lanOnly: Boolean = false,
    val forceRelay: Boolean = false,
    val requireApproval: Boolean = true,
)

/** 从首页发起的一次连接请求。 */
data class ConnectRequest(
    val deviceIdText: String,
    val viewOnly: Boolean,
)
