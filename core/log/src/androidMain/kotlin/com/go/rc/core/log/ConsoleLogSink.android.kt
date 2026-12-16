package com.go.rc.core.log

import android.util.Log as AndroidLog

// logcat 自带时间与级别，这里只交消息与异常摘要；Android 8.0 起 tag 不再限制 23 个字符（minSdk 26）。
internal actual fun writeToPlatformConsole(record: LogRecord) {
    val priority =
        when (record.level) {
            LogLevel.DEBUG -> AndroidLog.DEBUG
            LogLevel.INFO -> AndroidLog.INFO
            LogLevel.WARN -> AndroidLog.WARN
            LogLevel.ERROR -> AndroidLog.ERROR
        }
    AndroidLog.println(priority, record.tag, record.messageWithThrowable())
}
