package com.go.rc

import androidx.compose.ui.window.ComposeUIViewController
import com.go.rc.core.engine.cinterop.GORC_SCREEN_FEED_IDLE
import com.go.rc.core.engine.cinterop.gorc_screen_feed_set_state
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.listeningLanNetwork
import com.go.rc.core.storage.AppDirectories
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSearchPathDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIDevice
import platform.UIKit.UIScreen
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewController

/**
 * 供 SwiftUI 宿主（iosApp/iosApp/ContentView.swift）嵌入的共享 Compose 控制器。
 *
 * [screenCapturer] 为 iOS 27 起在应用里采集屏幕的实现，更早的系统为 null、改由广播扩展接手会话（ADR-032）。
 */
@Suppress("FunctionName")
@OptIn(ExperimentalForeignApi::class)
fun MainViewController(screenCapturer: IosScreenCapturer?): UIViewController {
    // 沙箱内的 Application Support 不会被系统清理，Caches 可能被清理，正好对应数据与缓存。
    var controller: UIViewController? = null
    val own =
        AppDirectories(
            dataDir = userDirectory(NSApplicationSupportDirectory),
            cacheDir = userDirectory(NSCachesDirectory),
        )
    // 广播扩展要用的数据放进共享钥匙串后才能共享屏幕（ADR-031）。要赶在 AppServices 读取之前搬好；只有几次钥匙串读写，很快。
    val shared = runBlocking { IosSharedData.open(own) }
    // 开发联调：在 iOS 27 上也走扩展，验证旧系统的流程（`devicectl … process launch --environment-variables`）。
    val capturer = screenCapturer.takeIf { NSProcessInfo.processInfo.environment["GORC_FORCE_BROADCAST"] == null }
    // 声明这个进程能共享屏幕，要赶在 AppServices 判断能不能被控之前。两条路都不通时保持缺省：只作主控端。
    val canShare = capturer != null || shared != null
    if (canShare) gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
    val environment =
        AppEnvironment(
            platform = DevicePlatform.IOS,
            directories = own,
            documents = shared?.documents,
            sharingProcess = shared?.let { IosSharingProcess(it, handsOver = capturer == null) },
            screenShareHost = capturer?.let(::IosScreenShareHost),
            lanNetwork = if (canShare) listeningLanNetwork() else null,
            displayRefreshRate =
                UIScreen.mainScreen.maximumFramesPerSecond
                    .toInt()
                    .takeIf { it > 0 },
            // iOS 16 起没有专门授权时只返回“iPhone”等型号名，仍比空着好。
            deviceName = UIDevice.currentDevice.name,
            clipboard = IosClipboard(),
            files = IosFilesHost { controller },
            // 开发联调：`SIMCTL_CHILD_GORC_DEBUG_CONNECT="局域网地址：… 临时密码：…" xcrun simctl launch …`。
            debugConnect = NSProcessInfo.processInfo.environment["GORC_DEBUG_CONNECT"] as? String,
            // 状态栏、键盘与系统菜单的颜色都由界面风格决定；跟随系统时必须撤掉指定，否则系统切换深浅色时收不到。
            onAppearanceChange = { dark, followsSystem ->
                val style =
                    when {
                        followsSystem -> UIUserInterfaceStyle.UIUserInterfaceStyleUnspecified
                        dark -> UIUserInterfaceStyle.UIUserInterfaceStyleDark
                        else -> UIUserInterfaceStyle.UIUserInterfaceStyleLight
                    }
                // 状态栏听外层 SwiftUI 的控制器，只设在自己身上不起作用，要设到窗口上。
                val window = controller?.view?.window
                if (window != null) window.overrideUserInterfaceStyle = style else controller?.overrideUserInterfaceStyle = style
            },
        )
    return ComposeUIViewController { App(environment) }.also { controller = it }
}

internal fun userDirectory(directory: NSSearchPathDirectory): String =
    requireNotNull(NSSearchPathForDirectoriesInDomains(directory, NSUserDomainMask, true).firstOrNull() as? String) {
        "取不到应用沙箱目录 $directory"
    }
