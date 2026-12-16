package com.go.rc.core.engine

import java.io.File

/** 指定引擎库绝对路径的系统属性；开发运行与 jvmTest 使用（core/engine/build.gradle.kts 设置）。 */
internal const val ENGINE_LIBRARY_PROPERTY = "gorc.engine.library"

private val loaded = lazy { loadOnce() }

/**
 * 桌面查找顺序：
 * 1. 系统属性 [ENGINE_LIBRARY_PROPERTY] 指定的文件（开发、测试）；
 * 2. Compose Desktop 打包后的资源目录 `compose.application.resources.dir`（desktopApp 把引擎放在那里）；
 * 3. `java.library.path`。
 */
internal actual fun loadEngineLibrary() {
    loaded.value
}

private fun loadOnce() {
    val fileName = System.mapLibraryName("gorc_engine")
    val explicit = System.getProperty(ENGINE_LIBRARY_PROPERTY)?.takeIf { it.isNotBlank() }?.let(::File)
    val packaged = System.getProperty("compose.application.resources.dir")?.let { File(it, fileName) }
    val file = listOfNotNull(explicit, packaged).firstOrNull { it.isFile }
    if (file != null) {
        System.load(file.absolutePath)
    } else {
        System.loadLibrary("gorc_engine")
    }
}
