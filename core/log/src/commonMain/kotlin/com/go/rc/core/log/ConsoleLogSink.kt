package com.go.rc.core.log

/**
 * 输出到平台控制台：Android logcat、桌面标准错误、Apple 统一日志（NSLog）、鸿蒙 hilog、浏览器控制台。
 *
 * 只用于开发调试与系统日志收集；用户“导出诊断日志”读取的是 core:storage 的滚动日志文件。
 */
object ConsoleLogSink : LogSink {
    override fun write(record: LogRecord) = writeToPlatformConsole(record)
}

internal expect fun writeToPlatformConsole(record: LogRecord)
