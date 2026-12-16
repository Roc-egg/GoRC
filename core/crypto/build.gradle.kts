import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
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
    }
}
