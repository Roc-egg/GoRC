package com.go.rc.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.go.rc.AndroidClipboard
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.AndroidLanNetwork
import com.go.rc.core.storage.AppDirectories

/** Android 宿主：全屏铺到系统栏下方，共享界面按 WindowInsets 自行避让。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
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
                lanNetwork = AndroidLanNetwork(this),
            )
        setContent { App(environment) }
    }
}
