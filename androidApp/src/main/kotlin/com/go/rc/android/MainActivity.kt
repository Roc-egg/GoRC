package com.go.rc.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.go.rc.AndroidClipboard
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.AndroidLanNetwork
import com.go.rc.core.storage.AppDirectories
import kotlinx.coroutines.CompletableDeferred

/** Android 宿主：全屏铺到系统栏下方，共享界面按 WindowInsets 自行避让。 */
class MainActivity : ComponentActivity() {
    /** 能否访问局域网；用户还没答复授权窗口时未完成，局域网发现等它（[AndroidLanNetwork]）。 */
    private val localNetworkAccess = CompletableDeferred<Boolean>()
    private val requestLocalNetwork =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { localNetworkAccess.complete(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ensureLocalNetworkAccess(firstLaunch = savedInstanceState == null)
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
                lanNetwork = AndroidLanNetwork(this, localNetworkAccess::await),
            )
        setContent { App(environment) }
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
    }
}
