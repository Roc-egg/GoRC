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
        from(engineOut.dir("linux-x86_64/lib")) {
            include("libgorc_engine.so")
            into("linux-x64")
        }
        from(engineOut.dir("linux-arm64/lib")) {
            include("libgorc_engine.so")
            into("linux-arm64")
        }
        into(layout.buildDirectory.dir("gorcEngineResources"))
    }

compose.desktop {
    application {
        mainClass = "com.go.rc.desktop.MainKt"

        nativeDistributions {
            appResourcesRootDir.set(layout.buildDirectory.dir("gorcEngineResources"))
            // 打包的精简 JRE 默认只含 java.base、java.desktop 等少数模块。局域网直连的 Ktor 服务端（ADR-024）
            // 用到 jdk.unsupported（ktor-server-core）与 java.management（ktor-utils），缺了只会在安装包里失败，开发运行时发现不了。
            // 新增依赖后用 ./gradlew :desktopApp:suggestRuntimeModules 复查。
            modules("java.management", "jdk.unsupported")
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
                iconFile.set(project.file("icons/gorc.icns"))
                appCategory = "public.app-category.utilities"
                // 局域网发现与直连（ADR-024）：macOS 15 起访问本地网络要经用户允许，系统弹窗显示这段说明；
                // 不允许时发往局域网的数据包都会失败（No route to host）。
                infoPlist {
                    extraKeysRawXml =
                        """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>Go远程需要访问本地网络，才能发现同一局域网内的设备并与之直连。</string>
                        <key>NSBonjourServices</key>
                        <array><string>_gorc._tcp</string></array>
                        """.trimIndent()
                }
                // jpackage 要求 macOS 版本号首位大于 0；1.0 之前 macOS 安装包固定为 1.0.0，正式 1.0 起与 versionName 一致。
                packageVersion = "1.0.0"
                dmgPackageVersion = "1.0.0"
            }

            windows {
                // Windows 安装包跨版本复用的升级标识，生成后不得修改。
                upgradeUuid = "D6CE87F0-2FEA-4CA3-B3DC-27EFCAB338BF"
                menuGroup = "Go远程"
                iconFile.set(project.file("icons/gorc.ico"))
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

/*
 * 本机开发用的稳定签名（docs/05 §9）：Compose 打出的 GoRC.app 是临时签名（ad-hoc），macOS 把屏幕录制、辅助功能授权绑在这一次
 * 构建的签名哈希上，重新打包后设置里的开关看着还开着，实际已不算数。设置 gorc.macos.signIdentity（写在
 * ~/.gradle/gradle.properties，值是证书的 SHA-1 指纹或完整名称，如 Apple Development 证书）后，createDistributable 完成时
 * 用它重签整个应用，授权就跟着证书走、跨构建保留。只是本机调试用：Apple Development 证书的应用拿到别的电脑上同样过不了
 * Gatekeeper，发布包另走 Developer ID 签名与公证。证书信息不进仓库，CI 不设这个属性，产物仍是临时签名。
 */
val macSignIdentity = providers.gradleProperty("gorc.macos.signIdentity")
val developmentApp = layout.buildDirectory.dir("compose/binaries/main/app/GoRC.app")
val signMacAppForDevelopment =
    tasks.register<Exec>("signMacAppForDevelopment") {
        description = "用 gorc.macos.signIdentity 指定的证书重签本机打包的 GoRC.app（开发用）。"
        // 配置缓存不能序列化脚本对象：闭包里只引用这里的局部值。
        val identity = macSignIdentity.orElse("")
        val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")
        onlyIf { onMac && identity.get().isNotEmpty() }
        val app = developmentApp.map { it.asFile.absolutePath }
        // 不开 hardened runtime：本机调试不需要，开了还要给 JVM 配 JIT 与动态库的豁免。--deep 连同内置 JRE 的动态库一起重签。
        argumentProviders.add(CommandLineArgumentProvider { listOf("--force", "--deep", "--sign", identity.get(), app.get()) })
        executable = "codesign"
    }
tasks.matching { it.name == "createDistributable" }.configureEach { finalizedBy(signMacAppForDevelopment) }
