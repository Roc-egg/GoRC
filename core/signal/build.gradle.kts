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
            dependencies { implementation(libs.ktor.client.okhttp) }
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
