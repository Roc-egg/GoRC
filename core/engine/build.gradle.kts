import com.go.rc.buildlogic.useNativeEngineInJvmTests
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess

plugins {
    id("gorc.kmp.library")
}

/** tools/native/build.sh 汇集的引擎产物：native/out/<平台>/lib。 */
val nativeOut: Directory = rootProject.layout.projectDirectory.dir("native/out")

/** Kotlin/Native 目标对应的引擎平台目录名，与 tools/native/build.sh 的平台参数一致。 */
fun enginePlatform(target: KotlinNativeTarget): String =
    when (target.konanTarget.name) {
        "ios_arm64" -> "ios-arm64"
        "ios_simulator_arm64" -> "iossim-arm64"
        "ohos_arm64" -> "ohos-arm64-v8a"
        else -> error("未给 Kotlin/Native 目标 ${target.konanTarget.name} 配置原生引擎")
    }

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // Android 与桌面 JVM 共用 JNI 绑定（docs/02 §2）；新版 Android KMP 插件的目标只能按平台类型匹配。
            group("jvmAndAndroid") {
                withJvm()
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core:log"))
        }
    }

    targets.withType<KotlinNativeTarget>().configureEach {
        val target = this
        val platform = enginePlatform(target)
        val libraryDir = nativeOut.dir("$platform/lib").asFile.absolutePath
        // 链接方式写进按目标生成的 .def：def 里的 linkerOpts 会记录到 klib，链接 Shared.framework / libkn.so 时生效；
        // 经命令行 extraOpts 传的链接参数不会被记录（libkn.so 曾因此缺少对 libgorc_engine.so 的依赖）。
        val generateDef =
            tasks.register("generateGorcEngineDef${target.name.replaceFirstChar(Char::uppercase)}") {
                val output = layout.buildDirectory.file("generated/cinterop/gorcEngine-${target.name}.def")
                val linkage =
                    if (platform.startsWith("ios")) {
                        // 合并后的静态库嵌入 klib：静态的 Shared.framework 随之带上引擎，Xcode 工程无需额外链接设置。
                        // 视频接收（B8）用到的系统框架：测试可执行文件等直接链接 klib 的产物据此链接。
                        listOf(
                            "staticLibraries = libgorc_engine.a",
                            "libraryPaths = $libraryDir",
                            "linkerOpts = -lc++ -framework VideoToolbox -framework CoreMedia -framework CoreVideo " +
                                "-framework AVFoundation -framework QuartzCore",
                        )
                    } else {
                        // 鸿蒙链接 libgorc_engine.so（静态 libc++），运行时与 libkn.so 一起放在 HAP 的 libs/arm64-v8a。
                        listOf("linkerOpts = -L$libraryDir -lgorc_engine")
                    }
                inputs.property("linkage", linkage)
                outputs.file(output)
                doLast {
                    output.get().asFile.writeText(
                        (listOf("headers = gorc/engine.h", "headerFilter = gorc/engine.h") + linkage).joinToString("\n", postfix = "\n"),
                    )
                }
            }
        compilations.getByName("main").cinterops.create("gorcEngine") {
            definitionFile.set(layout.file(generateDef.map { it.outputs.files.singleFile }))
            packageName = "com.go.rc.core.engine.cinterop"
            includeDirs(rootProject.file("native/engine/include"))
        }
    }
}

// iOS 的 cinterop 要嵌入静态库：缺产物时给出可操作的提示，而不是 cinterop 的“文件不存在”。
tasks.withType<CInteropProcess>().configureEach {
    val target = konanTarget.name
    if (target.startsWith("ios")) {
        val platform = if (target == "ios_arm64") "ios-arm64" else "iossim-arm64"
        val library = nativeOut.file("$platform/lib/libgorc_engine.a").asFile
        inputs.file(library).withPropertyName("gorcEngineLibrary").optional()
        doFirst {
            check(library.isFile) { "缺少原生引擎 ${library.path}：先运行 tools/native/build.sh $platform" }
        }
    }
}

// 桌面 jvmTest 加载本机构建的引擎（build-logic：useNativeEngineInJvmTests）。
useNativeEngineInJvmTests()
