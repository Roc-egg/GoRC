package com.go.rc.ui.controlled

import com.go.rc.controlled.ScreenShareHost
import com.go.rc.core.log.Logger
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.platformRtcEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Linux 的 Wayland 会话被控时（ADR-036）：共享屏幕与远程操作要在系统弹窗里允许，授权由引擎持有。这里负责两件应用层的事：
 * 用户点了“取消”之后再弹一次，以及用户在系统的共享提示里点了停止时结束会话。浮条仍是 [indicator]。
 */
class PortalScreenShareHost(
    private val indicator: DesktopControlledIndicator,
) : ScreenShareHost {
    private val log = Logger("host")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rtc: RtcEngine? by lazy { platformRtcEngine() }
    private val stopped = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var watch: Job? = null

    override val disconnectRequests: Flow<Unit> = merge(indicator.disconnectRequests, stopped)

    override fun onSessionChanged(peerName: String?) {
        indicator.onSessionChanged(peerName)
        watch?.cancel()
        watch =
            peerName?.let {
                scope.launch {
                    while (!sharing()) delay(POLL_MILLIS)
                    while (sharing()) delay(POLL_MILLIS)
                    // 会话正常结束时这个协程已经取消，走到这里就是用户在系统里停止了共享。
                    log.i { "屏幕共享已在系统里停止，结束会话" }
                    stopped.emit(Unit)
                }
            }
    }

    override fun requestScreenCapture() {
        scope.launch { rtc?.screenCapturePermission(request = true) }
    }

    private fun sharing(): Boolean = rtc?.screenCapturePermission(request = false) == true

    private companion object {
        const val POLL_MILLIS = 500L
    }
}

/** 现在是不是 Wayland 会话；与引擎（platform/linux/session_linux.cpp）用同样的判断。 */
fun isWaylandSession(): Boolean {
    val type = System.getenv("XDG_SESSION_TYPE").orEmpty()
    return type == "wayland" || (type != "x11" && !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty())
}
