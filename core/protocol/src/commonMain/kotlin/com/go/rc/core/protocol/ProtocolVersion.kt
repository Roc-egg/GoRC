package com.go.rc.core.protocol

import kotlinx.serialization.json.Json

/**
 * Go远程线协议版本（docs/03-protocol-and-security.md §2）。
 *
 * 主版本不同的两端拒绝连接；同一主版本内只允许追加字段与消息类型，接收端忽略不认识的字段。
 */
object ProtocolVersion {
    /** 当前实现的协议主版本。 */
    const val CURRENT: Int = 1
}

/** 信令、对端握手与控制通道共用的 JSON 配置：按 `type` 字段区分消息，忽略未知字段以兼容新版本。 */
val ProtocolJson: Json =
    Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
