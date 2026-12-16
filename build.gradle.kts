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

/**
 * 六端版本号一致性校验（docs/05 §9）：唯一来源是 gradle/libs.versions.toml 的 app-versionName / app-versionCode，
 * Xcode 工程、鸿蒙 app.json5 与原生引擎 CMake 工程各自手写了一份，发版时容易漏改，交给 CI 拦截。
 *
 * 写成带输入声明的任务类而不是脚本闭包：配置缓存只序列化这些属性，执行期不访问 Project。
 */
abstract class CheckVersionConsistency : DefaultTask() {
    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val iosConfig: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val harmonyAppConfig: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeCMakeLists: RegularFileProperty

    /** 只用于在报错里显示相对路径，不影响任务是否需要重跑。 */
    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @TaskAction
    fun check() {
        val expectedName = versionName.get()
        val expectedCode = versionCode.get()
        val problems = mutableListOf<String>()

        fun expect(
            file: RegularFileProperty,
            label: String,
            pattern: Regex,
            expected: String,
        ) {
            val path = file.get().asFile
            val shown = path.relativeTo(rootDirectory.get().asFile).invariantSeparatorsPath
            val actual = pattern.find(path.readText())?.groupValues?.get(1)
            when (actual) {
                null -> problems += "$shown：找不到 $label"
                expected -> Unit
                else -> problems += "$shown：$label = $actual，应为 $expected"
            }
        }

        val multiline = setOf(RegexOption.MULTILINE)
        expect(iosConfig, "MARKETING_VERSION", Regex("""^\s*MARKETING_VERSION\s*=\s*(\S+)\s*$""", multiline), expectedName)
        expect(iosConfig, "CURRENT_PROJECT_VERSION", Regex("""^\s*CURRENT_PROJECT_VERSION\s*=\s*(\S+)\s*$""", multiline), expectedCode)
        // JSON5 的键可以不加引号；锚定行首，避免匹配到注释里提到的字段名。
        expect(harmonyAppConfig, "versionName", Regex("""^\s*"?versionName"?\s*:\s*"([^"]*)"""", multiline), expectedName)
        expect(harmonyAppConfig, "versionCode", Regex("""^\s*"?versionCode"?\s*:\s*(\d+)""", multiline), expectedCode)
        expect(
            nativeCMakeLists,
            "project(gorc_engine VERSION …)",
            Regex("""project\(\s*gorc_engine\b[^)]*?\bVERSION\s+([0-9][0-9.]*)""", setOf(RegexOption.DOT_MATCHES_ALL)),
            expectedName,
        )

        if (problems.isNotEmpty()) {
            throw GradleException(
                "版本号与 gradle/libs.versions.toml（app-versionName = $expectedName，app-versionCode = $expectedCode）不一致：\n" +
                    problems.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle("版本号一致：$expectedName（$expectedCode）")
    }
}

tasks.register<CheckVersionConsistency>("checkVersionConsistency") {
    group = "verification"
    description = "校验 Xcode 工程、鸿蒙 app.json5、原生引擎 CMake 的版本号与 libs.versions.toml 一致（docs/05 §9）。"
    versionName.set(libs.versions.app.versionName)
    versionCode.set(libs.versions.app.versionCode)
    iosConfig.set(layout.projectDirectory.file("iosApp/Configuration/Config.xcconfig"))
    harmonyAppConfig.set(layout.projectDirectory.file("harmonyApp/AppScope/app.json5"))
    nativeCMakeLists.set(layout.projectDirectory.file("native/CMakeLists.txt"))
    rootDirectory.set(layout.projectDirectory)
}

// Node.js / Yarn / Binaryen 发行包的仓库在 settings.gradle.kts 统一声明，不让 Kotlin 插件在项目里自行添加仓库。
allprojects {
    fun Project.disableNodeRepositories() {
        extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec>()?.downloadBaseUrl?.set(null as String?)
        extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootEnvSpec>()?.downloadBaseUrl?.set(null as String?)
        extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenEnvSpec>()?.downloadBaseUrl?.set(null as String?)
    }
    plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin> { disableNodeRepositories() }
    plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin> { disableNodeRepositories() }
    plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin> { disableNodeRepositories() }
    plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenPlugin> { disableNodeRepositories() }
}
