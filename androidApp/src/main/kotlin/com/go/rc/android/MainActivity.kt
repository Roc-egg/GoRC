package com.go.rc.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.go.rc.AndroidClipboard
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.core.engine.AndroidAudioCapture
import com.go.rc.core.engine.AndroidScreenCapture
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.AndroidLanNetwork
import com.go.rc.core.storage.AppDirectories
import com.go.rc.files.AndroidFilesHost
import com.go.rc.update.androidUpdateInstaller
import kotlinx.coroutines.CompletableDeferred

/** Android 宿主：全屏铺到系统栏下方，共享界面按 WindowInsets 自行避让。 */
class MainActivity : ComponentActivity() {
    /** 能否访问局域网；用户还没答复授权窗口时未完成，局域网发现等它（[AndroidLanNetwork]）。 */
    private val localNetworkAccess = CompletableDeferred<Boolean>()
    private val requestLocalNetwork =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { localNetworkAccess.complete(it) }
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val requestScreenCapture: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            controlledHost.onConsentResult(result)
            if (result.resultCode == RESULT_OK) ensureNotifications()
        }

    private val requestSound =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { controlledHost.onSoundPermissionResult() }

    private val requestStorage = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { files.refresh() }
    private val files: AndroidFilesHost by lazy { AndroidFilesHost(this) { requestStorage.launch(it) } }

    /** 被控能力（ADR-026）。界面重建后由新的实例接替；旧界面的会话随旧界面结束。 */
    private val controlledHost: AndroidControlledHost by lazy {
        AndroidControlledHost(
            applicationContext,
            launchConsent = { intent -> requestScreenCapture.launch(intent) },
            launchSoundPermission = { requestSound.launch(Manifest.permission.RECORD_AUDIO) },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ensureLocalNetworkAccess(firstLaunch = savedInstanceState == null)
        // 共享代码启动时就查询本机能否被控，必须先设置好。
        AndroidControlledHost.current = controlledHost
        AndroidScreenCapture.host = controlledHost
        AndroidAudioCapture.host = controlledHost
        // Activity.display 要 Android 11；defaultDisplay 在所有版本可用。
        @Suppress("DEPRECATION")
        val refreshRate =
            windowManager.defaultDisplay.refreshRate
                .toInt()
                .takeIf { it > 0 }
        // 应用已关闭备份（allowBackup=false），filesDir 中的设置与安全存储密文不会被恢复到别的设备。
        val environment =
            AppEnvironment(
                platform = DevicePlatform.ANDROID,
                directories = AppDirectories(dataDir = filesDir.absolutePath, cacheDir = cacheDir.absolutePath),
                displayRefreshRate = refreshRate,
                deviceName =
                    android.provider.Settings.Global
                        .getString(contentResolver, android.provider.Settings.Global.DEVICE_NAME),
                clipboard = AndroidClipboard(this),
                files = files,
                lanNetwork = AndroidLanNetwork(this, localNetworkAccess::await),
                controlledHost = controlledHost,
                updateInstaller = androidUpdateInstaller(this),
                fullscreen = AndroidFullscreen(this),
                // 设置里可以不跟随系统的深浅色，状态栏与导航栏的图标要按界面实际的颜色来。
                onAppearanceChange = { dark, _ ->
                    darkAppearance = dark
                    applyAppearance()
                },
            )
        // Android 12 起在首页按返回是退到后台；更早的系统会销毁界面，正在进行的会话也跟着断开，改成一样的行为。
        // 界面里的返回处理后注册，优先于这里。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) onBackPressedDispatcher.addCallback(this) { moveTaskToBack(true) }
        setContent { App(environment) }
    }

    /** 界面现在是不是深色；会话页总是深色，与系统设置无关。 */
    private var darkAppearance: Boolean? = null

    private fun applyAppearance() {
        val dark = darkAppearance ?: return
        val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    /** 转屏后系统栏的图标颜色会按系统的深浅色重来，会话页的黑底上就看不见了；等界面处理完再设一次。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.postDelayed(::applyAppearance, APPEARANCE_DELAY_MILLIS)
    }

    /** 从系统设置里打开文件权限后回来。 */
    override fun onResume() {
        super.onResume()
        files.refresh()
    }

    override fun onDestroy() {
        if (AndroidControlledHost.current === controlledHost) {
            AndroidControlledHost.current = null
            AndroidScreenCapture.host = null
            AndroidAudioCapture.host = null
        }
        super.onDestroy()
    }

    /** 没有开启无障碍服务（只能查看）时没有应用外的浮条，通知是离开应用后唯一能断开的地方，这时才申请通知权限。 */
    private fun ensureNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ControlAccessibilityService.connected.value) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * Android 17 起访问局域网要授权（清单里有说明），首页一打开就要列出局域网设备，所以启动时就申请。
     * 界面重建时不再申请：窗口还开着的话结果会送到新的实例，重复申请反而会立即得到一次“拒绝”。
     */
    private fun ensureLocalNetworkAccess(firstLaunch: Boolean) {
        val granted =
            Build.VERSION.SDK_INT < LOCAL_NETWORK_PERMISSION_SDK ||
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        when {
            granted -> localNetworkAccess.complete(true)
            firstLaunch -> requestLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    private companion object {
        /** Android 17：更早的系统没有这个权限，访问局域网不受限制。 */
        const val LOCAL_NETWORK_PERMISSION_SDK = 37

        const val APPEARANCE_DELAY_MILLIS = 100L
    }
}
