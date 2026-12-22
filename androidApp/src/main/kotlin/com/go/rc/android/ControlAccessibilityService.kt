package com.go.rc.android

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.go.rc.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * 被控时执行对方操作的无障碍服务（ADR-026）：注入手势、系统导航、文字，并在所有应用之上显示会话浮条。
 *
 * 只声明了执行手势与输入文字的能力，没有声明读取窗口内容，也不接收任何无障碍事件（res/xml/control_service.xml）：
 * 看不到屏幕上的文字、不知道用户在用什么应用。没有被控会话时什么也不做，注入由会话层在检查授权后经 [AccessibilityInjector] 发起。
 */
class ControlAccessibilityService : AccessibilityService() {
    private var banner: View? = null

    override fun onServiceConnected() {
        instance = this
        mutableConnected.value = true
        AndroidControlledHost.current?.onInputServiceConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        hideBanner()
        if (instance === this) {
            instance = null
            mutableConnected.value = false
        }
        super.onDestroy()
    }

    /** 会话浮条（docs/01 §8.4）：常驻、不能关闭，只能拖开；显示期间保持亮屏（设了锁屏密码时，锁屏后系统可能停止共享屏幕）。主线程调用。 */
    @SuppressLint("ClickableViewAccessibility") // 触摸只用来拖动浮条，“断开”是标准的可点击控件。
    fun showBanner(
        peerName: String,
        onDisconnect: () -> Unit,
    ) {
        hideBanner()
        val density = resources.displayMetrics.density

        fun dp(value: Int) = (value * density).roundToInt()
        val label =
            TextView(this).apply {
                text = getString(R.string.session_banner, peerName)
                setTextColor(Color.WHITE)
                textSize = 13f
                maxWidth = dp(220)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        val disconnect =
            TextView(this).apply {
                text = getString(R.string.session_disconnect)
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isClickable = true
                setOnClickListener { onDisconnect() }
            }
        val view =
            LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(2), dp(4), dp(2))
                background =
                    GradientDrawable().apply {
                        setColor(BANNER_COLOR)
                        cornerRadius = dp(20).toFloat()
                    }
                addView(label)
                addView(disconnect)
            }
        val params =
            WindowManager
                .LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(4)
                }
        val windows = getSystemService(WINDOW_SERVICE) as WindowManager
        var startX = 0f
        var startY = 0f
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX - params.x
                    startY = event.rawY - params.y
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = (event.rawX - startX).roundToInt()
                    params.y = (event.rawY - startY).roundToInt().coerceAtLeast(0)
                    if (view.isAttachedToWindow) windows.updateViewLayout(view, params)
                }
            }
            true
        }
        windows.addView(view, params)
        banner = view
    }

    fun hideBanner() {
        val view = banner ?: return
        banner = null
        (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
    }

    companion object {
        private const val BANNER_COLOR = 0xE6B3261E.toInt()
        private val mutableConnected = MutableStateFlow(false)

        /** 用户是否开启了服务。 */
        val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

        /** 系统同一时间只连接一个实例；用户关闭服务后为 null。 */
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set
    }
}
