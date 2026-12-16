import java.io.StringReader
import java.util.Properties

rootProject.name = "GoRC"

pluginManagement {
    includeBuild("build-logic")

    // 鸿蒙构建（-Pgorc.ohos=true）改用 CPF-KMP-CMP 社区版 Kotlin 与 Compose 插件；默认构建不访问社区仓库。
    val ohosBuild = providers.gradleProperty("gorc.ohos").orNull == "true"
    repositories {
        if (ohosBuild) {
            maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/") {
                name = "CpfKmpCmp"
                // 社区仓库同时代理 Maven Central，只从这里取带社区后缀（如 -0.1.0、-0.1.0-03）的版本，其余仍走官方仓库。
                content { includeVersionByRegex(".*", ".*", ".+-\\d+\\.\\d+\\.\\d+(-\\d+)?") }
            }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

/** 是否构建鸿蒙产物；开启后版本目录换用社区版本，只包含共享模块。 */
val ohosBuild = providers.gradleProperty("gorc.ohos").orNull == "true"

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (ohosBuild) {
            maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/") {
                name = "CpfKmpCmp"
                content { includeVersionByRegex(".*", ".*", ".+-\\d+\\.\\d+\\.\\d+(-\\d+)?") }
            }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        // Kotlin/Wasm 的 Node.js 测试与 Web 打包所需的发行包（Node.js、Yarn、Binaryen，由 Kotlin 插件下载）。仓库只能在这里集中声明
        // （FAIL_ON_PROJECT_REPOS），根构建里关闭了插件自行添加仓库（build.gradle.kts）。
        ivy("https://nodejs.org/dist") {
            name = "NodeJsDistributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
        ivy("https://github.com/yarnpkg/yarn/releases/download") {
            name = "YarnDistributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.yarnpkg", "yarn") }
        }
        // Wasm 正式包的优化器 Binaryen（wasmJsBrowserDistribution）。
        ivy("https://github.com/WebAssembly/binaryen/releases/download") {
            name = "BinaryenDistributions"
            patternLayout { artifact("version_[revision]/binaryen-version_[revision]-[classifier].[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.github.webassembly", "binaryen") }
        }
    }
    if (ohosBuild) {
        versionCatalogs {
            // 默认的 gradle/libs.versions.toml 仍会导入，这里只覆盖其中带鸿蒙构件的社区版本。
            create("libs") {
                val overrides =
                    Properties().apply {
                        val file = layout.rootDirectory.file("gradle/ohos-versions.properties")
                        load(StringReader(providers.fileContents(file).asText.get()))
                    }
                overrides.forEach { (alias, version) -> version(alias.toString(), version.toString()) }
            }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// 基础设施：日志、原生引擎绑定、存储（docs/02 §2）。
include(":core:log")
include(":core:engine")
include(":core:storage")
// 领域、协议与会话逻辑：全部客户端共享，core:model 与 core:protocol 同时供服务端使用。
include(":core:model")
include(":core:protocol")
include(":core:crypto")
include(":core:rtc")
include(":core:media")
include(":core:signal")
include(":core:session")
// 共享 Compose 界面与应用装配；iOS 导出 Shared.framework，鸿蒙导出 libkn.so。
include(":shared")

if (!ohosBuild) {
    // 鸿蒙宿主是 harmonyApp（DevEco 工程）；社区版本不提供 JVM 与 Wasm 构件，这些模块只在默认构建中出现。
    include(":androidApp")
    include(":desktopApp")
    include(":webApp")
    include(":server")
}
