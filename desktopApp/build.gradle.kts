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

compose.desktop {
    application {
        mainClass = "com.go.rc.desktop.MainKt"

        nativeDistributions {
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
