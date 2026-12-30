package com.go.rc.core.protocol

/** 数据通道内容的编码方式。 */
enum class ChannelFormat {
    /** [ControlMessage] JSON 文本。 */
    JSON,

    /** [com.go.rc.core.protocol.realtime.RealtimeCodec] 定长二进制帧。 */
    REALTIME_BINARY,

    /** 带类型前缀的分块二进制（剪贴板图片、光标形状）。 */
    CHUNKED_BINARY,

    /** 文本为 [com.go.rc.core.protocol.file.FileMessage] JSON，二进制为数据块。 */
    FILE,
}

/**
 * 会话的固定数据通道（ADR-011，docs/03-protocol-and-security.md §9.1）。
 *
 * 全部使用预协商（negotiated = true）与固定 stream id，建链后不需要 DCEP 往返即可立刻收发。
 * 高频且只关心最新值的指针、光标走不可靠无序通道，丢包时不阻塞后续数据；按键与按钮必须可靠有序。
 */
enum class DataChannelSpec(
    val label: String,
    val streamId: Int,
    val ordered: Boolean,
    /** null 表示可靠传输；0 表示不重传。 */
    val maxRetransmits: Int?,
    val format: ChannelFormat,
) {
    CONTROL("gorc-control", 0, ordered = true, maxRetransmits = null, format = ChannelFormat.JSON),
    INPUT("gorc-input", 1, ordered = true, maxRetransmits = null, format = ChannelFormat.REALTIME_BINARY),
    POINTER("gorc-pointer", 2, ordered = false, maxRetransmits = 0, format = ChannelFormat.REALTIME_BINARY),
    CURSOR("gorc-cursor", 3, ordered = false, maxRetransmits = 0, format = ChannelFormat.REALTIME_BINARY),
    AUX("gorc-aux", 4, ordered = true, maxRetransmits = null, format = ChannelFormat.CHUNKED_BINARY),

    /** 旧版本没有这条通道：对方在 `caps` 里声明 `files` 后才能发（docs/03 §9.5）。 */
    FILE("gorc-file", 5, ordered = true, maxRetransmits = null, format = ChannelFormat.FILE),
}
