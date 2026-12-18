import com.go.rc.buildlogic.useNativeEngineInJvmTests
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("gorc.kmp.library")
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // 有原生引擎（OpenSSL）的平台共用一份实现；Web 用浏览器 API 与 @noble（ADR-017）。
            group("engineBacked") {
                withJvm()
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
                withNative()
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core:model"))
            api(project(":core:storage"))
        }
        matching { it.name == "engineBackedMain" }.configureEach {
            dependencies { implementation(project(":core:engine")) }
        }
        // Web 的全部原语（docs/03 §3）：CryptoProvider 是同步接口，WebCrypto 只有 Promise，所以都用 @noble。
        matching { it.name == "wasmJsMain" }.configureEach {
            dependencies {
                implementation(
                    npm(
                        "@noble/curves",
                        libs.versions.noble.curves
                            .get(),
                    ),
                )
                implementation(
                    npm(
                        "@noble/hashes",
                        libs.versions.noble.hashes
                            .get(),
                    ),
                )
                implementation(
                    npm(
                        "@noble/ciphers",
                        libs.versions.noble.ciphers
                            .get(),
                    ),
                )
            }
        }
    }
}

// Web 端密码学互操作在 Node.js 里跑已知答案测试（浏览器测试需要无头浏览器，CI 里没有）。
// 鸿蒙构建没有 wasmJs 目标，这里不能调用 wasmJs {}（会新建目标）。
if (providers.gradleProperty("gorc.ohos").orNull != "true") {
    kotlin {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs { nodejs() }
    }
}

useNativeEngineInJvmTests()
