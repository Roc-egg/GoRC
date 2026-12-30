package com.go.rc.android

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.go.rc.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 被控时盖在所有应用之上的会话浮条，由 [ControlAccessibilityService] 显示。只在主线程使用。
 * 用普通的 View 而不是 Compose：服务没有界面生命周期，浮条也只有几个控件。
 */
internal class SessionBanner(
    private val service: AccessibilityService,
    private val peerName: String,
    private val onDisconnect: () -> Unit,
) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private val collapse = Runnable { setExpanded(false) }

    private val detail =
        TextView(service).apply {
            setTextColor(DETAIL_COLOR)
            textSize = 11f
            maxWidth = dp(220)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
            visibility = View.GONE
        }
    private val bar = bar()
    private val tab = tab()
    private val root =
        FrameLayout(service).apply {
            addView(bar)
            addView(tab)
        }

    /** 收起后贴在哪一边、离屏幕上沿多远；用户拖过就记住。 */
    private var tabOnLeft = false
    private var tabY = dp(TAB_TOP_DP)

    private val params =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        )

    fun show() {
        setExpanded(true)
        windows.addView(root, params)
    }

    /** 开始传文件时展开一次，让拿着手机的人看到传的是什么。 */
    fun showDetail(text: String?) {
        val started = text != null && detail.visibility == View.GONE
        detail.text = text
        detail.visibility = if (text == null) View.GONE else View.VISIBLE
        if (started) setExpanded(true) else update()
    }

    fun remove() {
        root.removeCallbacks(collapse)
        if (root.isAttachedToWindow) windows.removeView(root)
    }

    private fun setExpanded(expanded: Boolean) {
        bar.visibility = if (expanded) View.VISIBLE else View.GONE
        tab.visibility = if (expanded) View.GONE else View.VISIBLE
        if (expanded) {
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.x = 0
            params.y = dp(4)
        } else {
            dockTab()
        }
        update()
        root.removeCallbacks(collapse)
        if (expanded) root.postDelayed(collapse, AUTO_COLLAPSE_MILLIS)
    }

    /** 用左右对齐而不是绝对坐标，横竖屏切换后仍贴着边。 */
    private fun dockTab() {
        params.gravity = Gravity.TOP or if (tabOnLeft) Gravity.LEFT else Gravity.RIGHT
        params.x = 0
        params.y = tabY
        // 贴边的一侧是直角，另一侧是圆角。
        val radius = dp(9).toFloat()
        val left = if (tabOnLeft) 0f else radius
        val right = if (tabOnLeft) radius else 0f
        tab.background =
            GradientDrawable().apply {
                setColor(BANNER_COLOR)
                // 深色界面上只有红点看得清，描一圈浅色边。
                setStroke(dp(1), TAB_BORDER_COLOR)
                cornerRadii = floatArrayOf(left, left, right, right, right, right, left, left)
            }
    }

    private fun update() {
        if (root.isAttachedToWindow) windows.updateViewLayout(root, params)
    }

    @SuppressLint("ClickableViewAccessibility") // 触摸只用来拖动浮条，“断开”是标准的可点击控件。
    private fun bar(): View {
        val label =
            TextView(service).apply {
                text = service.getString(R.string.session_banner, peerName)
                setTextColor(Color.WHITE)
                textSize = 13f
                maxWidth = dp(220)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
        val disconnect =
            TextView(service).apply {
                text = service.getString(R.string.session_disconnect)
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = pill(DISCONNECT_COLOR)
                isClickable = true
                setOnClickListener { onDisconnect() }
            }
        val margin =
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12)
            }
        return LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(5), dp(5), dp(5))
            background = pill(BANNER_COLOR)
            addView(
                LinearLayout(service).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label)
                    addView(detail)
                },
            )
            addView(disconnect, margin)
            setOnTouchListener(
                Drag(
                    onMove = { dx, dy ->
                        root.removeCallbacks(collapse)
                        params.x += dx
                        params.y = (params.y + dy).coerceAtLeast(0)
                        update()
                    },
                    onEnd = { root.postDelayed(collapse, AUTO_COLLAPSE_MILLIS) },
                ),
            )
        }
    }

    /** 收起后的小标签：一个红点，点一下展开，可以沿边上下拖、也可以拖到另一边。 */
    @SuppressLint("ClickableViewAccessibility", "RtlHardcoded") // 左右指屏幕的物理边，与文字方向无关。
    private fun tab(): View {
        val dot =
            View(service).apply {
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(DOT_COLOR)
                    }
            }
        return FrameLayout(service).apply {
            contentDescription = service.getString(R.string.session_banner, peerName)
            isClickable = true
            setOnClickListener { setExpanded(true) }
            addView(dot, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER))
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(44))
            setOnTouchListener(
                Drag(
                    onMove = { dx, dy ->
                        // 对齐右边时 x 是离右边的距离，方向相反。
                        params.x += if (tabOnLeft) dx else -dx
                        params.y = (params.y + dy).coerceAtLeast(0)
                        update()
                    },
                    onEnd = {
                        val screen = service.resources.displayMetrics.widthPixels
                        if (params.x > screen / 2) tabOnLeft = !tabOnLeft
                        tabY = params.y
                        dockTab()
                        update()
                    },
                    onClick = { performClick() },
                ),
            )
        }
    }

    /** 圆角取一个比高度大的值，系统会收成半圆的两端。 */
    private fun pill(color: Int) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(40).toFloat()
        }

    private fun dp(value: Int) = (value * density).roundToInt()

    /** 拖动：位移以上次回调为准；没有超过系统的触摸误差时算点击。 */
    private inner class Drag(
        private val onMove: (dx: Int, dy: Int) -> Unit,
        private val onEnd: () -> Unit,
        private val onClick: () -> Unit = {},
    ) : View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(
            view: View,
            event: MotionEvent,
        ): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    dragging = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    if (!dragging && abs(dx) < slop && abs(dy) < slop) return true
                    dragging = true
                    onMove(dx.roundToInt(), dy.roundToInt())
                    lastX = event.rawX
                    lastY = event.rawY
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) onEnd() else onClick()
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) onEnd()
                }
            }
            return true
        }
    }

    private companion object {
        // 与共享界面的浮层同色（ui/theme 的 GoRcColors.Hud、HudDanger、Danger）：浮在任何应用上都看得清。
        const val BANNER_COLOR = 0xF2171B26.toInt()
        const val TAB_BORDER_COLOR = 0x59FFFFFF
        const val DETAIL_COLOR = 0xFFAEB8D0.toInt()
        const val DOT_COLOR = 0xFFFF6A5E.toInt()
        const val DISCONNECT_COLOR = 0xFFD43A31.toInt()

        /** 会话开始（或点开）后展开这么久，够看清是谁在控制。 */
        const val AUTO_COLLAPSE_MILLIS = 6_000L

        /** 小标签默认离屏幕上沿的距离：避开状态栏和多数应用的标题栏按钮。 */
        const val TAB_TOP_DP = 160
    }
}
