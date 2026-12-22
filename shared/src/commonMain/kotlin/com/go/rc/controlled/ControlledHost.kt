package com.go.rc.controlled

import com.go.rc.core.rtc.InputInjector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * 宿主提供的被控能力（Android，ADR-026）：系统只给应用层开放接口的部分——共享屏幕的授权、无障碍注入、应用外的会话浮条。
 * 桌面由原生引擎直接完成，不需要它。
 */
interface ControlledHost {
    /** 注入对方的键鼠；用户没有开启相应的系统服务时 [InputInjector.hasPermission] 为 false。 */
    val inputInjector: InputInjector

    /** 用户是否已开启注入所需的系统服务（Android 无障碍服务）。 */
    val inputEnabled: StateFlow<Boolean>

    /** 打开系统设置，由用户自己开启。 */
    fun openInputSettings()

    /** 重新弹出系统的共享屏幕授权（用户上次点了取消）。 */
    fun requestScreenCapture()

    /** 用户在应用之外要求结束会话：点了浮条或通知上的“断开”，或在系统里停止了共享。 */
    val disconnectRequests: Flow<Unit>

    /** 被控会话开始时为对方名称，结束时为 null：显示、移除浮条，结束时停止共享屏幕。可以从任意线程调用。 */
    fun onSessionChanged(peerName: String?)
}
