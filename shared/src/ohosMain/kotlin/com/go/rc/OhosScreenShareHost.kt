@file:OptIn(ExperimentalForeignApi::class)

package com.go.rc

import com.go.rc.controlled.ScreenShareHost
import com.go.rc.core.log.Logger
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.platformRtcEngine
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * 鸿蒙被控时的屏幕共享（ADR-031）：授权弹窗、采集与停止都在引擎里，这里负责两件应用层的事——共享开始后申请长时任务，
 * 切到别的应用时画面不断；用户在系统的录屏胶囊里点了停止时结束会话。
 *
 * 应用窗口之外的提示就是系统的录屏胶囊：共享期间一直显示，应用关不掉，所以不用另做浮条。
 */
internal class OhosScreenShareHost(
    private val bridge: OhosPlatformBridge,
) : ScreenShareHost {
    private val log = Logger("host")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rtc: RtcEngine? by lazy { platformRtcEngine() }
    private val mutableDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var watch: Job? = null

    override val disconnectRequests: Flow<Unit> = mutableDisconnects.asSharedFlow()

    override fun onSessionChanged(
        peerName: String?,
        filesOnly: Boolean,
    ) {
        watch?.cancel()
        watch = null
        // 只传文件（ADR-042）：没有共享屏幕，也就没有“共享停了”可等。
        if (filesOnly) return
        if (peerName == null) {
            bridge.post { call("stopScreenShareTask") }
            return
        }
        watch =
            scope.launch {
                while (!sharing()) delay(POLL_MILLIS)
                bridge.post { call("startScreenShareTask") }
                while (sharing()) delay(POLL_MILLIS)
                // 没有画面的会话没有意义；会话正常结束时这个协程已经被取消，走不到这里。
                log.i { "屏幕共享已被停止，结束会话" }
                mutableDisconnects.emit(Unit)
            }
    }

    override fun requestScreenCapture() {
        rtc?.screenCapturePermission(request = true)
    }

    private fun sharing(): Boolean = rtc?.screenCapturePermission(request = false) == true

    private companion object {
        const val POLL_MILLIS = 500L
    }
}
