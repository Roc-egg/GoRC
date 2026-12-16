package com.go.rc.core.log

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import platform.PerformanceAnalysisKit.HiLog.LOG_APP
import platform.PerformanceAnalysisKit.HiLog.LOG_DEBUG
import platform.PerformanceAnalysisKit.HiLog.LOG_ERROR
import platform.PerformanceAnalysisKit.HiLog.LOG_INFO
import platform.PerformanceAnalysisKit.HiLog.LOG_WARN
import platform.PerformanceAnalysisKit.HiLog.OH_LOG_Print

/** hilog 业务领域标识（0x0000–0xFFFF 由应用自定），取 "GR" 的 ASCII，便于 `hilog -D` 过滤本应用。 */
private const val HILOG_DOMAIN: UInt = 0x4752u

// 鸿蒙应用的标准输出不进入 hilog，必须调用 OH_LOG_Print 才能在 DevEco 与 hilog 命令中看到。
// 不用 API 18 才有的 OH_LOG_PrintMsg：最低兼容 API 17（ADR-012），缺符号会导致 libkn.so 加载失败。
// hilog 默认把格式化参数当隐私数据打码，消息已经按 docs/05 §6 脱敏，所以用 %{public}s 明文输出。
@OptIn(ExperimentalForeignApi::class)
internal actual fun writeToPlatformConsole(record: LogRecord) {
    val level =
        when (record.level) {
            LogLevel.DEBUG -> LOG_DEBUG
            LogLevel.INFO -> LOG_INFO
            LogLevel.WARN -> LOG_WARN
            LogLevel.ERROR -> LOG_ERROR
        }
    memScoped {
        OH_LOG_Print(LOG_APP, level, HILOG_DOMAIN, record.tag, "%{public}s", record.messageWithThrowable().cstr.ptr)
    }
}
