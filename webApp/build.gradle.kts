import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

/** 网页据此知道网站上有没有部署更新的版本（ADR-037），发现后提示刷新。 */
val generateVersionFile =
    tasks.register("generateVersionFile") {
        val version =
            libs.versions.app.versionName
                .get()
        val directory = layout.buildDirectory.dir("generated/version")
        inputs.property("version", version)
        outputs.dir(directory)
        doLast {
            directory
                .get()
                .file("version.json")
                .asFile
                .writeText("{\"version\":\"$version\"}\n")
        }
    }

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "gorc.js"
            }
        }
        binaries.executable()
    }

    sourceSets {
        wasmJsMain {
            resources.srcDir(generateVersionFile)
        }
        wasmJsMain.dependencies {
            implementation(project(":shared"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.ui)
        }
    }
}
