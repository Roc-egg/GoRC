package com.go.rc.core.rtc

import java.io.File
import kotlin.test.fail

// build-logic 的 useNativeEngineInJvmTests 传入本机引擎路径；CI 的 macOS / Windows 任务用 -Pgorc.engine.tests=required。
actual fun rtcEngineUnderTest(): RtcEngine? {
    val path = System.getProperty("gorc.engine.library").orEmpty()
    if (path.isNotEmpty() && File(path).isFile) return platformRtcEngine()
    if (System.getProperty("gorc.engine.required").toBoolean()) {
        fail("要求运行引擎测试，但找不到 $path：先运行 tools/native/build.sh host（Windows 用 build-windows.ps1）")
    }
    println("跳过对端连接测试：本机未构建引擎（$path）")
    return null
}
