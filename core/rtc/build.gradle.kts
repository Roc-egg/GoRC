import com.go.rc.buildlogic.useNativeEngineInJvmTests
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("gorc.kmp.library")
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // 有原生引擎（libdatachannel）的平台共用一份实现（docs/02 §2：B4 起 core:rtc 依赖 core:engine）；
            // Web 将来走浏览器 RTCPeerConnection。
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
            api(project(":core:protocol"))
        }
        matching { it.name == "engineBackedMain" }.configureEach {
            dependencies { implementation(project(":core:engine")) }
        }
    }
}

// 桌面 jvmTest 经 JNI 加载本机构建的引擎，跑两个对端的数据通道收发。
useNativeEngineInJvmTests()
