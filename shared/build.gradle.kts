import com.go.rc.buildlogic.useNativeEngineInJvmTests
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("gorc.kmp.compose")
}

/** 是否构建鸿蒙产物；ohosArm64 目标由 gorc.kmp.library 约定插件声明。 */
val ohosBuild = providers.gradleProperty("gorc.ohos").orNull == "true"

/**
 * 生成 BuildInfo.kt：版本号与 gradle/libs.versions.toml 同源；默认信令服务器取 gradle.properties 的
 * gorc.defaultSignalServer（官方公共服务器，ADR-020），自建分发版可用 -Pgorc.defaultSignalServer=wss://… 覆盖。
 */
val generateBuildInfo =
    tasks.register("generateBuildInfo") {
        val versionName =
            libs.versions.app.versionName
                .get()
        val defaultSignalServer = providers.gradleProperty("gorc.defaultSignalServer").getOrElse("")
        val releasesUrl = providers.gradleProperty("gorc.releasesUrl").getOrElse("https://github.com/Roc-egg/GoRC/releases")
        val outputDirectory = layout.buildDirectory.dir("generated/buildInfo/commonMain/kotlin")
        inputs.property("versionName", versionName)
        inputs.property("defaultSignalServer", defaultSignalServer)
        inputs.property("releasesUrl", releasesUrl)
        outputs.dir(outputDirectory)
        doLast {
            val file = outputDirectory.get().file("com/go/rc/BuildInfo.kt").asFile
            file.parentFile.mkdirs()
            file.writeText(
                """
            |package com.go.rc
            |
            |/** 由 shared/build.gradle.kts 生成，请勿手改。 */
            |internal object BuildInfo {
            |    const val VERSION_NAME: String = "$versionName"
            |
            |    /** 设置里信令服务器留空时使用的地址；为空表示该构建没有内置服务器，只能用局域网或手动填写。 */
            |    const val DEFAULT_SIGNAL_SERVER: String = "$defaultSignalServer"
            |
            |    /** 从这里检查与下载更新（ADR-037）；自行分发的版本用 -Pgorc.releasesUrl 换成自己的，为空则不检查。 */
            |    const val RELEASES_URL: String = "$releasesUrl"
            |}
            |
                """.trimMargin(),
            )
        }
    }

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // 桌面与 Android 都用 java.nio 读写文件（ADR-041）；新版 Android KMP 插件的目标只能按平台类型匹配。
            group("jvmAndAndroid") {
                withJvm()
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
            }
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "Shared"
            isStatic = true
            binaryOption("bundleId", "com.go.rc.shared")
        }
    }

    if (ohosBuild) {
        targets.named("ohosArm64", KotlinNativeTarget::class.java) {
            binaries.sharedLib {
                // harmonyApp 的 CMake 与 NAPI 胶水按 libkn.so 和 libkn_api.h 链接。
                baseName = "kn"
                // 导出 Compose 的 ArkUI 桥接符号，供 NAPI 胶水注册 androidx_compose_ui_arkui_init。
                export(libs.compose.export)
            }
        }
    }

    sourceSets {
        androidMain.dependencies {
            // 应用内更新用到的兼容接口（ADR-037）。
            implementation(libs.androidx.core.ktx)
        }
        jvmTest.dependencies {
            // 离屏渲染界面（隐私屏）要用本机的 Skia 库；应用里由 desktopApp 带上。
            implementation(compose.desktop.currentOs)
        }
        commonMain {
            kotlin.srcDir(generateBuildInfo)
            dependencies {
                api(project(":core:session"))
                api(project(":core:storage"))
                implementation(project(":core:engine"))
                implementation(project(":core:signal"))
                implementation(libs.kotlinx.datetime)
                // 检查与下载更新（ADR-037）；引擎由 core:signal 按平台选择。
                implementation(libs.ktor.client.core)
                implementation(libs.kotlinx.ioCore)
                // 系统的返回键与返回手势（Android、鸿蒙）。
                implementation(libs.compose.backhandler)
            }
        }
        if (ohosBuild) {
            // 默认层级模板稍后才建立 ohosMain，这里按名称取用。
            maybeCreate("ohosMain").dependencies {
                api(libs.compose.export)
            }
        }
    }
}

/** tools/native/build.sh ohos-arm64-v8a 的产物。 */
val ohosEngineLibrary: File = rootProject.file("native/out/ohos-arm64-v8a/lib/libgorc_engine.so")

if (ohosBuild) {
    // 把鸿蒙动态库、导出头文件和 Compose 资源复制到 DevEco 工程 harmonyApp，之后由 hvigor 打包 HAP。
    listOf("Debug", "Release").forEach { buildType ->
        // 鸿蒙上 Compose 资源从 rawfile/composeResources/<资源包名> 读取，包名与生成的 Res 类一致。
        // 必须取 Compose 处理后的资源（strings.xml 已转换为 values/strings.commonMain.cvr）：直接拷贝源码目录，
        // 运行时第一次读取文案就会因找不到 .cvr 崩溃（B1 真机闪退的原因）。
        // 用 Sync 而不是 Copy：目标目录只属于本任务，源码里删掉的资源目录也要随之删除，避免旧文案被打进 HAP。
        val syncResources =
            tasks.register<Sync>("sync${buildType}ComposeResourcesToHarmonyApp") {
                group = "harmony"
                from(tasks.named("assembleOhosArm64MainResources")) {
                    include("composeResources/**")
                    eachFile { path = path.removePrefix("composeResources/") }
                }
                includeEmptyDirs = false
                into(rootProject.layout.projectDirectory.dir("harmonyApp/entry/src/main/resources/rawfile/composeResources"))
            }
        tasks.register<Copy>("publish${buildType}BinariesToHarmonyApp") {
            group = "harmony"
            description = "把 ${buildType.lowercase()} 版 libkn.so、libkn_api.h 与 Compose 资源复制到 harmonyApp。"
            dependsOn("link${buildType}SharedOhosArm64", syncResources)
            val binaryDirectory = layout.buildDirectory.dir("bin/ohosArm64/${buildType.lowercase()}Shared")
            into(rootProject.layout.projectDirectory.dir("harmonyApp/entry"))
            from(binaryDirectory) {
                include("libkn.so")
                into("libs/arm64-v8a")
            }
            from(binaryDirectory) {
                include("libkn_api.h")
                into("src/main/cpp/include/arm64-v8a")
            }
            // libkn.so 动态链接原生引擎（core:engine 的 cinterop），两者放在同一目录随 HAP 安装。
            from(ohosEngineLibrary) {
                into("libs/arm64-v8a")
            }
        }
    }

    // 链接 libkn.so 需要 tools/native/build.sh ohos-arm64-v8a 的产物；缺少时给出可操作的提示，而不是链接器的“找不到 -lgorc_engine”。
    tasks.matching { it.name.startsWith("link") && it.name.endsWith("SharedOhosArm64") }.configureEach {
        val library = ohosEngineLibrary
        inputs.files(library).withPropertyName("gorcEngineLibrary")
        doFirst {
            check(library.isFile) { "缺少原生引擎 ${library.path}：先运行 tools/native/build.sh ohos-arm64-v8a" }
        }
    }
}

// Windows 的全屏要引擎配合（WindowsFullscreenTest）。
useNativeEngineInJvmTests()
