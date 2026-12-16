// 约定插件只在编译期引用官方 AGP 与 KGP 的 API；运行时使用根构建 plugins {} 加载的插件，
// 鸿蒙构建因此也能直接复用这里的约定（社区版 KGP 的 ohosArm64() 通过反射调用，见 GoRcBuild.kt）。
dependencyResolutionManagement {
    repositories {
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
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
include(":convention")
