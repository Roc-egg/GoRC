@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.go.rc

import androidx.compose.ui.napi.JsEnv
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
 * @param bridge harmonyApp 的 PlatformBridge.ets 实例：局域网发现、写剪贴板、设备名与刷新率（[OhosPlatformBridge]）。
 * @return 交给 `@cpf-kmp-cmp/compose` 的 `Compose` 组件渲染的控制器。
 */
@CName("MainArkUIViewController")
@Suppress("FunctionName")
fun MainArkUIViewController(
    env: napi_env,
    filesDirectory: String,
    cacheDirectory: String,
    bridge: napi_value,
): napi_value {
    initMainHandler(env)
    // 桥对象的 napi 调用要用到组件库的 JsEnv；它平时由 ComposeArkUIViewController 初始化，这里要先用，先初始化（重复调用无害）。
    JsEnv.init(env)
    val platform = OhosPlatformBridge(bridge)
    val environment =
        AppEnvironment(
            platform = DevicePlatform.HARMONY_OS,
            directories = AppDirectories(dataDir = filesDirectory, cacheDir = cacheDirectory),
            displayRefreshRate = platform.displayRefreshRate(),
            deviceName = platform.deviceName(),
            clipboard = OhosClipboard(platform, cacheDirectory),
            files = OhosFilesHost(platform, cacheDirectory),
            lanNetwork = OhosLanNetwork(platform),
            screenShareHost = OhosScreenShareHost(platform),
            onAppearanceChange = { dark, _ -> platform.setSystemBarDark(dark) },
        )
    return ComposeArkUIViewController(env) { App(environment) }
}
