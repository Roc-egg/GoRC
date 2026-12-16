@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.go.rc

import androidx.compose.ui.window.ComposeArkUIViewController
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.initMainHandler
import platform.ArkTS.ArkTS_Napi_NativeModule.napi_env
import platform.ArkTS.ArkTS_Napi_NativeModule.napi_value
import kotlin.experimental.ExperimentalNativeApi

/**
 * 供 harmonyApp 的 NAPI 胶水（entry/src/main/cpp/napi_init.cpp）调用，创建承载共享 Compose 界面的 ArkUI 控制器。
 *
 * 目录由 ArkTS 从应用上下文读取后传入，不在 Kotlin 中写死沙箱路径。
 *
 * @param env 当前 ArkTS 线程的 NAPI 环境。
 * @param filesDirectory 应用私有文件目录，用于保存设置、最近连接与信任设备。
 * @param cacheDirectory 应用缓存目录，用于滚动日志。
 * @return 交给 `@cpf-kmp-cmp/compose` 的 `Compose` 组件渲染的控制器。
 */
@CName("MainArkUIViewController")
@Suppress("FunctionName")
fun MainArkUIViewController(
    env: napi_env,
    filesDirectory: String,
    cacheDirectory: String,
): napi_value {
    initMainHandler(env)
    val environment =
        AppEnvironment(
            platform = DevicePlatform.HARMONY_OS,
            directories = AppDirectories(dataDir = filesDirectory, cacheDir = cacheDirectory),
        )
    return ComposeArkUIViewController(env) { App(environment) }
}
