package com.go.rc.core.log

import platform.Foundation.NSLog

// NSLog 进入 Apple 统一日志，真机上可在“控制台”应用里查看；println 只在 Xcode 调试时可见。
// 消息作为格式串传入，先把 % 转义，避免消息里的 % 被当成格式说明符读取栈上的数据。
internal actual fun writeToPlatformConsole(record: LogRecord) {
    NSLog("${record.level.letter} ${record.tag}: ${record.messageWithThrowable()}".replace("%", "%%"))
}
