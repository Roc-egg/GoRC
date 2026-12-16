package com.go.rc.core.log

// Kotlin/Wasm 的 println 输出到浏览器控制台。
internal actual fun writeToPlatformConsole(record: LogRecord) {
    println(record.formatLine())
}
