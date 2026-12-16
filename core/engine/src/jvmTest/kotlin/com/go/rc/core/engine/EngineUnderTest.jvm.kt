package com.go.rc.core.engine

import java.io.File
import kotlin.test.fail

// core/engine/build.gradle.kts 把本机引擎路径传进来；CI 的 macOS / Windows 任务用 -Pgorc.engine.tests=required。
actual fun engineUnderTest(): NativeEngine? {
    val path = System.getProperty(ENGINE_LIBRARY_PROPERTY).orEmpty()
    if (path.isNotEmpty() && File(path).isFile) return Engines.load()
    if (System.getProperty("gorc.engine.required").toBoolean()) {
        fail("要求运行引擎测试，但找不到 $path：先运行 tools/native/build.sh host（Windows 用 build-windows.ps1）")
    }
    println("跳过原生引擎测试：本机未构建引擎（$path）")
    return null
}
