package com.go.rc.core.log

// 桌面端用标准错误：标准输出可能被打包后的启动器丢弃，标准错误在终端和 IDE 里都可见。
internal actual fun writeToPlatformConsole(record: LogRecord) {
    System.err.println(record.formatLine())
}
