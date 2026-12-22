import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("gorc.kmp.library")
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // Android 与桌面共用 OkHttp 引擎。
            group("jvmAndAndroid") {
                withJvm()
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core:protocol"))
            api(project(":core:crypto"))
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
        }
        matching { it.name == "jvmAndAndroidMain" }.configureEach {
            dependencies {
                implementation(libs.ktor.client.okhttp)
                // 局域网直连（ADR-024、ADR-026）：桌面与 Android 被控端监听 /v1/lan。
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.websockets)
            }
        }
        // 桌面用 JmDNS 发布与浏览，Android 用系统的 NsdManager。
        jvmMain.dependencies {
            implementation(libs.jmdns)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        matching { it.name == "wasmJsMain" }.configureEach {
            dependencies { implementation(libs.ktor.client.js) }
        }
        // 鸿蒙只有社区版 CIO 引擎（docs/05 §11）。
        matching { it.name == "ohosMain" }.configureEach {
            dependencies { implementation(libs.ktor.client.cio) }
        }
    }
}

// 端到端测试（SignalEndToEndTest）在进程内启动真实的信令服务端；:server 只在默认构建中存在。
// 只是测试依赖：客户端代码本身不依赖服务端（docs/02 §2）。
if (providers.gradleProperty("gorc.ohos").orNull != "true") {
    kotlin.sourceSets.matching { it.name == "jvmTest" }.configureEach {
        dependencies {
            implementation(project(":server"))
            implementation(libs.ktor.server.netty)
        }
    }
}
