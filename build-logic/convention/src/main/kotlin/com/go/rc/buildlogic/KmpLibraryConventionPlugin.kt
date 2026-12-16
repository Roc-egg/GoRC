package com.go.rc.buildlogic

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.ExtensionAware
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * 全部客户端共享 KMP 模块的目标平台约定（ADR-002）。
 *
 * - 默认构建：Android、iOS（真机 + Apple Silicon 模拟器）、JVM（Windows/macOS 桌面与服务端）、wasmJs（Web）。
 * - 鸿蒙构建（-Pgorc.ohos=true）：Android、iOS、ohosArm64；社区版本没有 JVM 与 Wasm 构件，不声明这两个目标。
 */
class KmpLibraryConventionPlugin : Plugin<Project> {
    @OptIn(ExperimentalWasmDsl::class)
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            pluginManager.apply("org.jetbrains.kotlin.plugin.serialization")
            pluginManager.apply("com.android.kotlin.multiplatform.library")

            val kotlin = extensions.getByType<KotlinMultiplatformExtension>()
            val android = (kotlin as ExtensionAware).extensions.getByType<KotlinMultiplatformAndroidLibraryTarget>()
            android.apply {
                namespace = goRcNamespace
                compileSdk = libs.version("android-compileSdk").toInt()
                minSdk = libs.version("android-minSdk").toInt()
                compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
                withHostTest {}
            }

            kotlin.apply {
                iosArm64()
                iosSimulatorArm64()
                if (isOhosBuild) {
                    ohosArm64Reflective()
                } else {
                    jvm {
                        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
                    }
                    wasmJs {
                        browser()
                    }
                }
                compilerOptions {
                    // expect/actual 类在 Kotlin 2.x 仍为 Beta，平台适配层需要它。
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
                sourceSets.getByName("commonMain").dependencies {
                    implementation(libs.library("kotlinx-coroutinesCore"))
                }
                sourceSets.getByName("commonTest").dependencies {
                    implementation(libs.library("kotlin-test"))
                    implementation(libs.library("kotlinx-coroutinesTest"))
                }
            }
        }
    }
}
