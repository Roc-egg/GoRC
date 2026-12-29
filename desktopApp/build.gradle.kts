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
            // Windows 安装包由 tools/windows/package-msi.ps1、Ubuntu 的由 tools/linux/package-deb.sh 从应用目录打，原因见脚本。
            targetFormats(TargetFormat.Dmg)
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
                iconFile.set(project.file("icons/gorc.ico"))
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
 * 给打包出的 GoRC.app 重新签名。Compose 打出来的是临时签名（ad-hoc），macOS 把录屏、辅助功能的授权绑在这一次构建的签名
 * 哈希上，重新打包后设置里的开关看着还开着，实际已不算数；用同一张证书签名，授权就跟着证书走。
 *
 * - gorc.macos.signIdentity：证书的 SHA-1 指纹或完整名称。发布由 tools/macos/package-dmg.sh 传入固定的发布证书（ADR-039）；
 *   本机调试写在 ~/.gradle/gradle.properties，如 Apple Development 证书。没有设置就保持临时签名。证书信息不进仓库。
 * - gorc.macos.signKeychain：证书所在的钥匙串文件，不设时在系统的搜索列表里找。
 */
val macSignIdentity = providers.gradleProperty("gorc.macos.signIdentity")
val macSignKeychain = providers.gradleProperty("gorc.macos.signKeychain")
val packagedMacApp = layout.buildDirectory.dir("compose/binaries/main/app/GoRC.app")
val signMacApp =
    tasks.register<Exec>("signMacApp") {
        description = "用 gorc.macos.signIdentity 指定的证书重签打包出的 GoRC.app。"
        // 配置缓存不能序列化脚本对象：闭包里只引用这里的局部值。
        val identity = macSignIdentity.orElse("")
        val keychain = macSignKeychain.orElse("")
        val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")
        onlyIf { onMac && identity.get().isNotEmpty() }
        val app = packagedMacApp.map { it.asFile }
        doFirst {
            // jpackage 打 DMG 时，看到应用标着“没有签名”会往里加一个文件、再换回临时签名。
            val state = app.get().resolve("Contents/app/.jpackage.xml")
            state.writeText(state.readText().replace("<signed>false</signed>", "<signed>true</signed>"))
        }
        // 不开 hardened runtime：没有公证用不上，开了还要给 JVM 配 JIT 与动态库的豁免。--deep 连同内置 JRE 的动态库一起重签。
        argumentProviders.add(
            CommandLineArgumentProvider {
                val from = keychain.get().let { if (it.isEmpty()) emptyList() else listOf("--keychain", it) }
                listOf("--force", "--deep", "--sign", identity.get()) + from + app.get().absolutePath
            },
        )
        executable = "codesign"
    }
tasks.matching { it.name == "createDistributable" }.configureEach { finalizedBy(signMacApp) }
tasks.matching { it.name == "packageDmg" }.configureEach { dependsOn(signMacApp) }
signMacApp.configure { mustRunAfter(tasks.matching { it.name == "createDistributable" }) }
