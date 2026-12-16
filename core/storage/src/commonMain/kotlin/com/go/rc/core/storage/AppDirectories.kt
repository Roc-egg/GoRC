package com.go.rc.core.storage

import kotlinx.io.files.Path

/**
 * 应用私有目录（docs/02 §8），由各平台宿主在启动时提供绝对路径；浏览器没有文件系统，Web 端为 null。
 *
 * 不在共享代码里拼沙箱路径：Android 的 filesDir、iOS 的 Application Support、鸿蒙的 filesDir 都只能由宿主取得。
 */
data class AppDirectories(
    /** 设置、最近连接等需要长期保留的数据。 */
    val dataDir: String,
    /** 日志等可被系统清理的数据。 */
    val cacheDir: String,
) {
    /** 滚动日志目录（[RollingFileLogSink]）。 */
    val logDir: String get() = Path(cacheDir, "logs").toString()
}

/** 文档与安全存储条目名：小写字母、数字、`.`、`_`、`-`，直接用作文件名，因此不允许路径分隔符。 */
private val StorageNamePattern = Regex("[a-z0-9][a-z0-9._-]{0,63}")

internal fun requireStorageName(name: String) {
    require(StorageNamePattern.matches(name) && !name.endsWith(TEMP_SUFFIX)) { "存储条目名不合法：$name" }
}

/** 原子写入时使用的临时文件后缀；条目名不得以它结尾，避免与临时文件冲突。 */
internal const val TEMP_SUFFIX = ".tmp"
