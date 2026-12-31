import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import javax.inject.Inject

/**
 * 把 tools/native/build.sh 产出的 native/out/android-<abi>/lib/libgorc_engine.so 按 ABI 目录汇集，作为 jniLibs 打进 APK。
 * 调试包缺少某个 ABI 时只告警（运行时显示“引擎不可用”），发布包缺少则构建失败。
 */
abstract class CollectGorcEngineLibraries : DefaultTask() {
    @get:Internal
    abstract val engineDirectory: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val requireAll: Property<Boolean>

    /** 只用于增量判断；不存在的文件会被忽略。 */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val libraries: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun collect() {
        files.delete { delete(outputDirectory) }
        for (abi in abis.get()) {
            val library = engineDirectory.file("android-$abi/lib/libgorc_engine.so").get().asFile
            when {
                library.isFile -> {
                    files.copy {
                        from(library)
                        into(outputDirectory.dir(abi))
                    }
                }

                requireAll.get() -> {
                    throw GradleException("缺少原生引擎 ${library.path}：先运行 tools/native/build.sh android-$abi")
                }

                else -> {
                    logger.warn("未找到 ${library.path}，APK 不含 $abi 的原生引擎（先运行 tools/native/build.sh android-$abi）")
                }
            }
        }
    }
}

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":shared"))
    // 被控（ADR-026）：屏幕采集的宿主桥 AndroidScreenCapture。
    implementation(project(":core:engine"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    debugImplementation(libs.compose.uiTooling)
    androidTestImplementation(project(":core:storage"))
    androidTestImplementation(project(":core:session"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.kotlin.test)
}

val engineAbis = listOf("arm64-v8a", "x86_64")

/**
 * 发布签名（docs/05 §9，签名材料不进仓库）：先找环境变量（CI 从 Actions Secrets 注入），再找 gorc.android.keystoreProperties
 * 指向的属性文件（本机写在 ~/.gradle/gradle.properties），最后找仓库根目录被忽略的 keystore.properties。
 * 属性文件的键为 storeFile、storePassword、keyAlias、keyPassword。都没有时发布包不签名（装不上），调试包不受影响。
 */
val releaseSigning: Map<String, String>? =
    run {
        val env = System.getenv()
        val fromEnv =
            mapOf(
                "storeFile" to env["GORC_ANDROID_KEYSTORE_FILE"],
                "storePassword" to env["GORC_ANDROID_KEYSTORE_PASSWORD"],
                "keyAlias" to env["GORC_ANDROID_KEY_ALIAS"],
                "keyPassword" to (env["GORC_ANDROID_KEY_PASSWORD"] ?: env["GORC_ANDROID_KEYSTORE_PASSWORD"]),
            )
        if (fromEnv.values.all { !it.isNullOrBlank() }) return@run fromEnv.mapValues { it.value!! }
        val file =
            providers
                .gradleProperty("gorc.android.keystoreProperties")
                .orNull
                ?.let { File(it.replaceFirst("~", System.getProperty("user.home"))) }
                ?: rootProject.file("keystore.properties")
        if (!file.isFile) return@run null
        val properties = Properties().apply { file.inputStream().use { load(it) } }
        listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
            .associateWith { properties.getProperty(it).orEmpty() }
            .takeIf { values -> values.values.all { it.isNotBlank() } }
    }

android {
    namespace = "com.go.rc"
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.go.rc"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        targetSdk =
            libs.versions.android.targetSdk
                .get()
                .toInt()
        versionCode =
            libs.versions.app.versionCode
                .get()
                .toInt()
        versionName =
            libs.versions.app.versionName
                .get()
        // 原生引擎只为 64 位 ARM 与 x86_64（模拟器）构建，见 docs/02-architecture.md §3。
        ndk {
            abiFilters += engineAbis
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        releaseSigning?.let { values ->
            create("release") {
                storeFile = file(values.getValue("storeFile"))
                storePassword = values.getValue("storePassword")
                keyAlias = values.getValue("keyAlias")
                keyPassword = values.getValue("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

androidComponents {
    onVariants { variant ->
        val collect =
            tasks.register<CollectGorcEngineLibraries>("collect${variant.name.replaceFirstChar(Char::uppercase)}GorcEngine") {
                val engineOut = rootProject.layout.projectDirectory.dir("native/out")
                engineDirectory.set(engineOut)
                abis.set(engineAbis)
                requireAll.set(variant.buildType == "release")
                libraries.from(engineAbis.map { engineOut.file("android-$it/lib/libgorc_engine.so") })
            }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(collect, CollectGorcEngineLibraries::outputDirectory)
    }
}
