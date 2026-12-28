package com.go.rc.android

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.go.rc.FullscreenHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 会话页全屏：隐藏状态栏与导航栏，按对方画面的形状转屏；从边缘滑一下系统栏会临时出来。退出后方向交还系统。 */
class AndroidFullscreen(
    private val activity: Activity,
) : FullscreenHost {
    private val mutableActive = MutableStateFlow(false)
    override val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    private val bars get() = WindowCompat.getInsetsController(activity.window, activity.window.decorView)

    override fun enter(portrait: Boolean) {
        // “跟随重力”的那一种：横着拿时两个方向都行，不管用户有没有锁定旋转。
        activity.requestedOrientation =
            if (portrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        mutableActive.value = true
    }

    override fun exit() {
        if (!mutableActive.value) return
        mutableActive.value = false
        bars.show(WindowInsetsCompat.Type.systemBars())
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
