package com.go.rc.core.log

import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** 级别的单字母缩写，与 logcat 习惯一致，便于在日志文件里按列过滤。 */
val LogLevel.letter: Char
    get() =
        when (this) {
            LogLevel.DEBUG -> 'D'
            LogLevel.INFO -> 'I'
            LogLevel.WARN -> 'W'
            LogLevel.ERROR -> 'E'
        }

/**
 * 一行文本格式，滚动日志文件与桌面控制台共用：
 *
 * `<ISO-8601 UTC 时间> <级别字母> <tag>: <消息>[ | <异常类型>: <异常消息>]`
 *
 * 时间用 UTC，用户导出的诊断日志与服务端日志可以直接对齐，不受设备时区影响。
 */
@OptIn(ExperimentalTime::class)
fun LogRecord.formatLine(): String = "${Instant.fromEpochMilliseconds(timestampMillis)} ${level.letter} $tag: ${messageWithThrowable()}"

/**
 * 消息加异常摘要，不含时间与级别：logcat、NSLog、hilog 自带这两项。
 *
 * 异常只取类型与消息（[LogRecord] 的约定），不输出堆栈：堆栈里的参数与路径可能含敏感信息，
 * 诊断需要的定位信息由 tag 与消息提供。
 */
fun LogRecord.messageWithThrowable(): String {
    val error = throwable ?: return message
    val type = error::class.simpleName ?: "Throwable"
    return if (error.message.isNullOrEmpty()) "$message | $type" else "$message | $type: ${error.message}"
}
