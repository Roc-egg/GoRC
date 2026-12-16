package com.go.rc

import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * 用户设置（docs/01-product-design.md §8.5），由 [com.go.rc.data.SettingsRepository] 持久化为带版本号的 JSON。
 *
 * 属性名就是 JSON 字段名：改名或改类型必须提升版本并写迁移；只追加带默认值的新字段不需要。
 */
@Serializable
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
    /** 自建中继的长期凭据（coturn `user=` 配置）。 */
    val relayUsername: String = "",
    /** 中继密码只存平台安全存储（[com.go.rc.core.storage.SecretStore]），不写进设置 JSON。 */
    @Transient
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
