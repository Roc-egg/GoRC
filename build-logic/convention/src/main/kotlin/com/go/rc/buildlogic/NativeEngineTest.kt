package com.go.rc.buildlogic

import org.gradle.api.Project
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test

/**
 * 让模块的桌面 jvmTest 加载本机构建的原生引擎（tools/native/build.sh host / build-windows.ps1 的产物）。
 *
 * 测试通过系统属性 `gorc.engine.library` 找到引擎；本机未构建时引擎相关测试跳过，
 * CI 的 macOS / Windows 任务用 `-Pgorc.engine.tests=required` 要求必须运行。
 */
fun Project.useNativeEngineInJvmTests() {
    val nativeOut = rootProject.layout.projectDirectory.dir("native/out")
    val required = providers.gradleProperty("gorc.engine.tests").orNull == "required"
    // 鸿蒙构建没有 JVM 目标，也就没有 jvmTest。
    tasks.withType(Test::class.java).matching { it.name == "jvmTest" }.configureEach {
        val os = System.getProperty("os.name").lowercase()
        val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x86_64"
        val library =
            when {
                os.contains("mac") -> nativeOut.file("macos-$arch/lib/libgorc_engine.dylib")
                os.contains("win") -> nativeOut.file("windows-x64/lib/gorc_engine.dll")
                os.contains("linux") -> nativeOut.file("linux-$arch/lib/libgorc_engine.so")
                else -> null
            }
        if (library != null) {
            systemProperty("gorc.engine.library", library.asFile.absolutePath)
            // 引擎库重新编译后测试必须重跑，不能用构建缓存里的旧结果。
            inputs
                .files(library)
                .withPropertyName("gorcEngineLibrary")
                .withPathSensitivity(PathSensitivity.NONE)
        }
        systemProperty("gorc.engine.required", required)
    }
}
