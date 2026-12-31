package com.go.rc.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.AwtClipboard
import com.go.rc.background.DesktopBackground
import com.go.rc.background.DesktopWindows
import com.go.rc.background.SingleInstance
import com.go.rc.background.applyAppearance
import com.go.rc.background.centeredWindowState
import com.go.rc.background.limitSize
import com.go.rc.background.unifyTitleBar
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories
import com.go.rc.core.storage.ProfileSecretStore
import com.go.rc.files.ClipboardStaging
import com.go.rc.files.DesktopFilesHost
import com.go.rc.system.AUTOSTART_ARGUMENT
import com.go.rc.system.DesktopKeepAwake
import com.go.rc.system.desktopAutostart
import com.go.rc.ui.controlled.ControlledFloatingBar
import com.go.rc.ui.controlled.DesktopControlledIndicator
import com.go.rc.ui.controlled.DesktopPrivacyHost
import com.go.rc.ui.controlled.PortalScreenShareHost
import com.go.rc.ui.controlled.isWaylandSession
import com.go.rc.update.TAKE_OVER_ARGUMENT
import com.go.rc.update.desktopUpdateInstaller
import com.go.rc.update.takeOverSecrets
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Image
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component
import java.awt.Container
import java.awt.DisplayMode
import java.awt.GraphicsEnvironment
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/** Windows / macOS / Linux 桌面入口（JVM）。原生引擎经 JNI 加载，见 docs/02-architecture.md §3.4。 */
fun main(args: Array<String>) {
    // 更新时旧版本把钥匙串里的机密交过来（ADR-039）：存好就退出，不能打开界面，也不能去占“只开一个”的锁。
    if (TAKE_OVER_ARGUMENT in args) exitProcess(if (takeOverSecrets(System.`in`)) 0 else 1)
    // Windows：远程画面由引擎在画面组件（重量级 Canvas）的 HWND 上直接呈现；禁止 AWT 用 GDI 擦背景，
    // 否则缩放窗口时会与交换链的画面互相覆盖、闪烁。必须在 AWT 初始化之前设置，其他系统忽略此属性。
    System.setProperty("sun.awt.noerasebackground", "true")
    val base = desktopEnvironment(desktopProfile())
    val autostarted = AUTOSTART_ARGUMENT in args
    // 已经在运行（窗口可能收起了）：叫它显示出来，这一个不再打开。
    val instance = base.directories?.let { SingleInstance.acquire(File(it.dataDir), wake = !autostarted) ?: return println("GoRC 已经在运行") }
    val indicator = DesktopControlledIndicator()
    val background = DesktopBackground.create(autostarted, base.directories?.dataDir, iconImage(), quit = ::quit)
    instance?.onRequest { background?.bringToFront() }
    val controlsWidth = if (base.platform == DevicePlatform.MACOS) MAC_WINDOW_CONTROLS_WIDTH else 0
    // 不能收起的桌面用它把主窗口叫到前面；能收起的由 [background] 负责。
    val mainRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val windows = DesktopWindows(controlsWidth, ::windowIcon) { background?.bringToFront() ?: mainRequests.tryEmit(Unit) }
    // Wayland 不许应用自己截屏和模拟输入，要用户在系统弹窗里允许（ADR-036）。
    val portal = if (base.platform == DevicePlatform.LINUX && isWaylandSession()) PortalScreenShareHost(indicator) else null
    val clipboard = AwtClipboard()
    val clipboardFiles = base.directories?.let { ClipboardStaging(Path.of(it.cacheDir, "clipboard-files"), clipboard).apply { start() } }
    val environment =
        base.copy(
            // 仅诊断：本机多开联调时只用回环地址收集候选（docs/02 §8）。
            rtcBindAddress =
                (
                    System.getProperty(
                        "gorc.rtc.bindAddress",
                    ) ?: System.getenv("GORC_RTC_BIND_ADDRESS")
                )?.trim()?.ifEmpty { null },
            displayRefreshRate = primaryRefreshRate(),
            deviceName = computerName()?.let { name -> desktopProfile()?.let { "$name（$it）" } ?: name },
            clipboard = clipboard,
            files = DesktopFilesHost(base.platform, controlsWidth, clipboardFiles),
            screenShareHost = portal,
            controlledIndicator = portal ?: indicator,
            privacyHost = base.directories?.let { DesktopPrivacyHost(it.dataDir) },
            // 多开的实例共用同一个应用，由默认配置的那一个负责更新与自启动。
            updateInstaller = base.directories?.takeIf { base.profile == null }?.let { desktopUpdateInstaller(it.cacheDir) },
            autostart = if (base.profile == null) desktopAutostart() else null,
            keepAwake = DesktopKeepAwake(),
            background = background,
            windows = windows,
            // jpackage 打出的启动器会设这个属性；没有就是 ./gradlew :desktopApp:run 之类的开发运行。
            developmentLaunch = System.getProperty("jpackage.app-path") == null,
        )
    application {
        val shown = background?.windowShown?.collectAsState()?.value ?: true
        // 不能收起的桌面，登录后自动启动时最小化。
        val state = remember { centeredWindowState(1120, 720).apply { isMinimized = autostarted && background == null } }
        var mainWindow by remember { mutableStateOf<ComposeWindow?>(null) }
        MainWindowEffects(merge(background?.frontRequests ?: emptyFlow(), mainRequests), shown, state, mainWindow)
        // 关掉主窗口不影响正在控制的设备（ADR-042）：该退出时先收起来，等最后一个控制窗口也关掉再退出。
        var leaving by remember { mutableStateOf(false) }
        val visible = shown && !state.isMinimized
        LaunchedEffect(visible) { if (visible) leaving = false }
        LaunchedEffect(leaving, windows.anyOpen) { if (leaving && !windows.anyOpen) exitApplication() }
        Window(
            onCloseRequest = {
                when {
                    background?.closeWindow() == true -> {
                        Unit
                    }

                    windows.anyOpen -> {
                        leaving = true
                        background?.hide() ?: run { state.isMinimized = true }
                    }

                    else -> {
                        exitApplication()
                    }
                }
            },
            visible = shown,
            title = environment.profile?.let { "Go远程（$it）" } ?: "Go远程",
            state = state,
            icon = remember { windowIcon() },
        ) {
            SideEffect {
                mainWindow = window
                windows.mainWindow = window
            }
            val hosted =
                remember {
                    window.limitSize(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)
                    portal?.window = window
                    if (environment.platform == DevicePlatform.MACOS) environment.inUnifiedWindow(window) else environment
                }
            App(hosted)
        }
        windows.Show()
        ControlledFloatingBar(indicator)
    }
}

/**
 * 收起与叫回窗口（ADR-038）。放在应用的组合里而不是窗口里：窗口隐藏后，里面的组合不再推进。
 *
 * 界面里不只有画面，还有连接服务器、弹出确认这些事，隐藏时也得照常进行，所以由 [advanceHidden] 代替屏幕刷新来推进。
 */
@Composable
private fun MainWindowEffects(
    frontRequests: Flow<Unit>,
    shown: Boolean,
    state: WindowState,
    window: ComposeWindow?,
) {
    if (window == null) return
    LaunchedEffect(window) {
        frontRequests.collect {
            state.isMinimized = false
            window.comeToFront()
        }
    }
    LaunchedEffect(shown, window) {
        while (!shown) {
            window.advanceHidden()
            delay(HIDDEN_FRAME_MILLIS)
        }
    }
}

/** Windows 不让后台程序抢到最前面，只会闪任务栏；临时置顶一下就可以。 */
private suspend fun ComposeWindow.comeToFront() {
    // 刚从隐藏改为显示，等窗口真的出来。
    withTimeoutOrNull(1_000) { while (!isShowing) delay(20) }
    isAlwaysOnTop = true
    toFront()
    requestFocus()
    isAlwaysOnTop = false
}

private fun ComposeWindow.advanceHidden() {
    val layer = findSkiaLayer(contentPane) ?: return
    PictureRecorder().use { recorder ->
        val canvas = recorder.beginRecording(Rect.makeWH(1f, 1f))
        layer.renderDelegate?.onRender(canvas, layer.width.coerceAtLeast(1), layer.height.coerceAtLeast(1), System.nanoTime())
        recorder.finishRecordingAsPicture().close()
    }
}

private fun findSkiaLayer(component: Component): SkiaLayer? =
    component as? SkiaLayer ?: (component as? Container)?.components?.firstNotNullOfOrNull(::findSkiaLayer)

/** 隐藏时隔多久推进一次：别人等着确认时，四分之一秒内就能弹出来，平时也不占处理器。 */
private const val HIDDEN_FRAME_MILLIS = 250L

/** macOS：界面铺到标题栏下面，顶部要让开左上角的按钮；深浅色跟着应用的设置。 */
private fun AppEnvironment.inUnifiedWindow(window: ComposeWindow): AppEnvironment {
    window.unifyTitleBar()
    return copy(
        windowControlsWidth = MAC_WINDOW_CONTROLS_WIDTH,
        onAppearanceChange = { dark, _ -> window.applyAppearance(dark) },
    )
}

/** 从托盘退出：执行关闭钩子，引擎与会话随之收尾。不能在界面线程上等它结束，关闭钩子里要用到界面线程。 */
private fun quit() {
    Thread { exitProcess(0) }.start()
}

/** 窗口、任务栏与托盘的图标（design/branding/export-icons.py 导出）。安装包的图标另在 build.gradle.kts 里指定。 */
private fun iconBytes(): ByteArray = checkNotNull(object {}.javaClass.getResourceAsStream("/gorc-icon.png")).use { it.readBytes() }

private fun windowIcon(): Painter = BitmapPainter(Image.makeFromEncoded(iconBytes()).toComposeImageBitmap())

private fun iconImage(): BufferedImage = ImageIO.read(iconBytes().inputStream())

/** 关闭、最小化、全屏三个按钮连同两侧留白的宽度（dp）。 */
private const val MAC_WINDOW_CONTROLS_WIDTH = 62

/** 再窄的话首页的设备码与输入框放不下。 */
private const val MIN_WINDOW_WIDTH = 400
private const val MIN_WINDOW_HEIGHT = 560

/**
 * 本机多开的配置名（docs/02 §8）：系统属性 `gorc.profile` 或环境变量 `GORC_PROFILE`，
 * 例如在一台 Mac 上同时运行主控端与被控端。不合法时直接退出，避免悄悄落回默认配置、两个实例共用一个身份。
 */
private fun desktopProfile(): String? {
    val profile = (System.getProperty("gorc.profile") ?: System.getenv("GORC_PROFILE"))?.trim()?.ifEmpty { null } ?: return null
    require(ProfileSecretStore.ProfileNamePattern.matches(profile)) { "gorc.profile 只能是 1～16 位小写字母或数字：$profile" }
    return profile
}

/**
 * 主显示器刷新率（主控端经 `caps` 告诉被控端，限制帧率）。AWT 取不到（无头环境、系统报告“未知”）时返回 null。
 * 应用窗口在副屏上时可能与副屏不同，多显示器的细化随显示器切换一起做。
 */
private fun primaryRefreshRate(): Int? =
    try {
        GraphicsEnvironment
            .getLocalGraphicsEnvironment()
            .defaultScreenDevice.displayMode.refreshRate
            .takeIf { it != DisplayMode.REFRESH_RATE_UNKNOWN && it > 0 }
    } catch (_: Exception) {
        null
    }

/**
 * 系统的计算机名（对方确认窗口、局域网设备列表里显示）：Windows 为 `COMPUTERNAME`，macOS 为“共享”设置里的电脑名称
 * （`scutil --get ComputerName`，macOS 自己的 Bonjour 也广播它）。取不到时用主机名，再不行返回 null。
 */
private fun computerName(): String? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val name =
        try {
            when {
                os.startsWith("windows") -> {
                    System.getenv("COMPUTERNAME")
                }

                os.startsWith("mac") -> {
                    val process = ProcessBuilder("scutil", "--get", "ComputerName").redirectErrorStream(true).start()
                    val output =
                        process.inputStream
                            .bufferedReader(Charsets.UTF_8)
                            .readText()
                            .trim()
                    output.takeIf { process.waitFor() == 0 }
                }

                else -> {
                    null
                }
            } ?: InetAddress.getLocalHost().hostName.removeSuffix(".local")
        } catch (_: Exception) {
            null
        }
    return name?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DEVICE_NAME_LENGTH)
}

/**
 * 按操作系统选平台与目录：
 * - Windows：数据 `%APPDATA%\GoRC`（随漫游配置），缓存 `%LOCALAPPDATA%\GoRC\Cache`（只在本机）；
 * - macOS：`~/Library/Application Support/GoRC` 与 `~/Library/Caches/GoRC`；
 * - Linux：`$XDG_DATA_HOME/GoRC` 与 `$XDG_CACHE_HOME/GoRC`（ADR-036）。
 */
private fun desktopEnvironment(profile: String?): AppEnvironment {
    val home = System.getProperty("user.home")
    // 多开的实例各用一套目录：设置、设备码、日志互不干扰。
    val appDir = profile?.let { "$APP_DIR-$it" } ?: APP_DIR
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("windows") -> {
            val roaming = System.getenv("APPDATA") ?: File(home, "AppData/Roaming").path
            val local = System.getenv("LOCALAPPDATA") ?: File(home, "AppData/Local").path
            AppEnvironment(
                platform = DevicePlatform.WINDOWS,
                directories = AppDirectories(File(roaming, appDir).path, File(File(local, appDir), "Cache").path),
                profile = profile,
            )
        }

        os.startsWith("mac") -> {
            AppEnvironment(
                platform = DevicePlatform.MACOS,
                directories =
                    AppDirectories(
                        dataDir = File(home, "Library/Application Support/$appDir").path,
                        cacheDir = File(home, "Library/Caches/$appDir").path,
                    ),
                profile = profile,
            )
        }

        else -> {
            val data = System.getenv("XDG_DATA_HOME") ?: File(home, ".local/share").path
            val cache = System.getenv("XDG_CACHE_HOME") ?: File(home, ".cache").path
            AppEnvironment(
                platform = DevicePlatform.LINUX,
                directories = AppDirectories(File(data, appDir).path, File(cache, appDir).path),
                profile = profile,
            )
        }
    }
}

private const val APP_DIR = "GoRC"

/** 设备名上限：局域网 TXT 记录与确认窗口标题都放得下。 */
private const val MAX_DEVICE_NAME_LENGTH = 40
