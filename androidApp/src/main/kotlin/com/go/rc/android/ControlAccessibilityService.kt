package com.go.rc.android

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 被控时执行对方操作的无障碍服务（ADR-026）：注入手势、系统导航、文字，并在所有应用之上显示会话浮条。
 *
 * 只声明了执行手势与输入文字的能力，没有声明读取窗口内容，也不接收任何无障碍事件（res/xml/control_service.xml）：
 * 看不到屏幕上的文字、不知道用户在用什么应用。没有被控会话时什么也不做，注入由会话层在检查授权后经 [AccessibilityInjector] 发起。
 */
class ControlAccessibilityService : AccessibilityService() {
    private var banner: SessionBanner? = null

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

    /**
     * 会话浮条（docs/01 §8.4）：先展开显示 [title]（谁在控制、谁在传文件）与“断开”，几秒后自动收成贴在屏幕边缘的小标签，不挡住画面；点小标签再展开。
     * 两种样子都能拖开，但没有办法让它完全消失，否则就成了隐蔽的控制（ADR-030）。
     * 显示期间保持亮屏（设了锁屏密码时，锁屏后系统可能停止共享屏幕）。主线程调用。
     */
    fun showBanner(
        title: String,
        onDisconnect: () -> Unit,
    ) {
        hideBanner()
        banner = SessionBanner(this, title, onDisconnect).also { it.show() }
    }

    /** 浮条上的第二行：对方正在取走、放入什么文件（ADR-041）；null 为没有在传。主线程调用。 */
    fun showBannerDetail(text: String?) {
        banner?.showDetail(text)
    }

    fun hideBanner() {
        banner?.remove()
        banner = null
    }

    companion object {
        private val mutableConnected = MutableStateFlow(false)

        /** 用户是否开启了服务。 */
        val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

        /** 系统同一时间只连接一个实例；用户关闭服务后为 null。 */
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set
    }
}
