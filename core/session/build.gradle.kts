import com.go.rc.buildlogic.useNativeEngineInJvmTests

plugins {
    id("gorc.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":core:model"))
            api(project(":core:protocol"))
            api(project(":core:crypto"))
            api(project(":core:rtc"))
            api(project(":core:media"))
            // 局域网直连信令的连接与地址类型（LanPeerTransport，ADR-024）。
            api(project(":core:signal"))
        }
    }
}

// 握手测试用真实的密码学原语（桌面 jvmTest 加载本机构建的原生引擎；没有时跳过）。
useNativeEngineInJvmTests()
