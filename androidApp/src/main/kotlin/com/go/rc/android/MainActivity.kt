package com.go.rc.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories

/** Android 宿主：全屏铺到系统栏下方，共享界面按 WindowInsets 自行避让。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // 应用已关闭备份（allowBackup=false），filesDir 中的设置与安全存储密文不会被恢复到别的设备。
        val environment =
            AppEnvironment(
                platform = DevicePlatform.ANDROID,
                directories = AppDirectories(dataDir = filesDir.absolutePath, cacheDir = cacheDir.absolutePath),
            )
        setContent { App(environment) }
    }
}
