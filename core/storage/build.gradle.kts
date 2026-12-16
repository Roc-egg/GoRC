import com.go.rc.buildlogic.useNativeEngineInJvmTests
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
    id("gorc.kmp.library")
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // 桌面（macOS 钥匙串、Windows DPAPI）与鸿蒙（Asset Store Kit）的安全存储都走原生引擎，共用一份实现。
            group("engineSecrets") {
                withJvm()
                withCompilations { it.target.name == "ohosArm64" }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core:log"))
            api(libs.kotlinx.serializationJson)
            implementation(libs.kotlinx.ioCore)
        }
        // 只有这两个平台依赖原生引擎（docs/02 §2 依赖规则）。
        matching { it.name == "engineSecretsMain" }.configureEach {
            dependencies { implementation(project(":core:engine")) }
        }
    }
}

useNativeEngineInJvmTests()
