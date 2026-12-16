package com.go.rc.core.log

/**
 * 日志级别（docs/05 §6）。发布版默认不输出 [DEBUG]。
 */
enum class LogLevel {
    /** 开发诊断。 */
    DEBUG,

    /** 会话生命周期关键节点。 */
    INFO,

    /** 可恢复的异常。 */
    WARN,

    /** 需要处理的失败。 */
    ERROR,
}

/**
 * 一条日志。
 *
 * [message] 在进入任何 [LogSink] 之前必须已经脱敏：密码、密钥、SDP 全文、完整 IP、剪贴板、按键内容
 * 一律不得出现（docs/05 §6），脱敏用 `Redact` 中的工具完成。
 */
data class LogRecord(
    /** 自 Unix 纪元起的毫秒数。 */
    val timestampMillis: Long,
    val level: LogLevel,
    /** 来源模块或类，例如 `engine`、`signal`。 */
    val tag: String,
    val message: String,
    /** 异常只记录类型与消息，不记录可能含敏感数据的对象内容。 */
    val throwable: Throwable? = null,
)

/**
 * 日志输出目标：控制台、滚动文件（core:storage）等。
 *
 * 实现必须线程安全，且不得阻塞调用方太久：引擎回调线程也会写日志。
 */
fun interface LogSink {
    fun write(record: LogRecord)
}
