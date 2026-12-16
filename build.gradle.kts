plugins {
    // 避免各子项目在独立类加载器中重复加载插件；build-logic 的约定插件也从这里取得 AGP 与 KGP。
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.spotless)
}

spotless {
    kotlin {
        target(
            "androidApp/src/**/*.kt",
            "desktopApp/src/**/*.kt",
            "webApp/src/**/*.kt",
            "server/src/**/*.kt",
            "shared/src/**/*.kt",
            "core/*/src/**/*.kt",
            "build-logic/convention/src/**/*.kt",
        )
        ktlint(libs.versions.ktlint.get())
    }
    kotlinGradle {
        target(
            "*.gradle.kts",
            "*/*.gradle.kts",
            "core/*/*.gradle.kts",
            "build-logic/*.gradle.kts",
            "build-logic/convention/*.gradle.kts",
        )
        ktlint(libs.versions.ktlint.get())
    }
}
