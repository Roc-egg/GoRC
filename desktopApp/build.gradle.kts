import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutinesSwing)
}

/**
 * 原生引擎放进 Compose Desktop 的应用资源目录（按 <系统>-<架构> 分目录），运行与安装包里由
 * compose.application.resources.dir 指向当前平台那一份，core:engine 从那里加载。
 * 来源是 tools/native/build.sh macos-* 与 tools/native/build-windows.ps1 的产物；本机没构建的平台跳过。
 */
val collectEngineResources =
    tasks.register<Sync>("collectEngineResources") {
        val engineOut = rootProject.layout.projectDirectory.dir("native/out")
        from(engineOut.dir("macos-arm64/lib")) {
            include("libgorc_engine.dylib")
            into("macos-arm64")
        }
        from(engineOut.dir("macos-x86_64/lib")) {
            include("libgorc_engine.dylib")
            into("macos-x64")
        }
        from(engineOut.dir("windows-x64/lib")) {
            include("gorc_engine.dll")
            into("windows-x64")
        }
        into(layout.buildDirectory.dir("gorcEngineResources"))
    }

compose.desktop {
    application {
        mainClass = "com.go.rc.desktop.MainKt"

        nativeDistributions {
            appResourcesRootDir.set(layout.buildDirectory.dir("gorcEngineResources"))
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "GoRC"
            packageVersion =
                libs.versions.app.versionName
                    .get()
            description = "开源、端到端加密的跨平台远程控制"
            vendor = "GoRC"
            licenseFile.set(rootProject.file("LICENSE"))

            macOS {
                bundleID = "com.go.rc"
                dockName = "Go远程"
                appCategory = "public.app-category.utilities"
                // jpackage 要求 macOS 版本号首位大于 0；1.0 之前 macOS 安装包固定为 1.0.0，正式 1.0 起与 versionName 一致。
                packageVersion = "1.0.0"
                dmgPackageVersion = "1.0.0"
            }

            windows {
                // Windows 安装包跨版本复用的升级标识，生成后不得修改。
                upgradeUuid = "D6CE87F0-2FEA-4CA3-B3DC-27EFCAB338BF"
                menuGroup = "Go远程"
                perUserInstall = true
                dirChooser = false
            }
        }
    }
}

// prepareAppResources 把当前平台的资源复制给 run 与打包任务，先汇集引擎。
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(collectEngineResources) }

// 本机多开（docs/02 §8）：./gradlew :desktopApp:run -Pgorc.profile=b 以独立的目录与设备身份再开一个实例；
// -Pgorc.rtc.bindAddress=127.0.0.1 只用回环地址收集候选（仅诊断，避开 TUN 代理）。
val desktopRunProperties = listOf("gorc.profile", "gorc.rtc.bindAddress").associateWith { providers.gradleProperty(it) }
tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    desktopRunProperties.forEach { (name, value) -> value.orNull?.let { systemProperty(name, it) } }
}
