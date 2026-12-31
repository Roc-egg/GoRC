package com.go.rc.controlled

import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.session.link.FileTransfer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * 应用窗口之外的被控提示（docs/01 §7.4 的会话浮条）：Android 是无障碍服务的悬浮窗，桌面是置顶小窗口。
 * 信任的设备可以免确认连接（ADR-027），应用窗口又可能最小化着，这时它是本机用户唯一能看到的提示。
 */
interface ControlledIndicator {
    /**
     * 被控会话开始时为对方名称，结束时为 null：显示、移除浮条。[filesOnly] 为只传文件的会话（ADR-042）：对方看不到屏幕，
     * 不要去申请共享屏幕。可以从任意线程调用。
     */
    fun onSessionChanged(
        peerName: String?,
        filesOnly: Boolean = false,
    )

    /** 对方正在取走或放入文件（ADR-041）；没有在传时为 null。会话期间进度一变就调用，可以从任意线程。 */
    fun onFileTransfer(transfer: FileTransfer?) = Unit

    /**
     * 对方能不能听本机播放的声音（ADR-045），在 [onSessionChanged] 之前调用。Android 据此在共享屏幕之前先问一次“录制音频”，
     * 免得用户离开应用以后问不了。
     */
    fun onSoundAllowed(allowed: Boolean) = Unit

    /** 正在把本机播放的声音传给对方：浮条上要看得出来。可以从任意线程调用。 */
    fun onSoundSharing(sharing: Boolean) = Unit

    /** 用户在浮条（或 Android 的通知）上点了“断开”，或在系统里停止了共享。 */
    val disconnectRequests: Flow<Unit>
}

/**
 * 每次会话都要用户在系统弹窗里允许共享屏幕的平台（Android、鸿蒙）。会话结束时（[onSessionChanged] 为 null）还要停止共享屏幕。
 */
interface ScreenShareHost : ControlledIndicator {
    /** 重新弹出系统的共享屏幕授权（用户上次点了取消）。 */
    fun requestScreenCapture()
}

/**
 * 宿主提供的被控能力（Android，ADR-026）：系统只给应用层开放接口的部分——共享屏幕的授权、无障碍注入、应用外的会话浮条。
 * 桌面由原生引擎直接完成，不需要它；鸿蒙只共享画面（ADR-031），只有 [ScreenShareHost]。
 */
interface ControlledHost : ScreenShareHost {
    /** 注入对方的键鼠；用户没有开启相应的系统服务时 [InputInjector.hasPermission] 为 false。 */
    val inputInjector: InputInjector

    /** 用户是否已开启注入所需的系统服务（Android 无障碍服务）。 */
    val inputEnabled: StateFlow<Boolean>

    /** 打开系统设置，由用户自己开启。 */
    fun openInputSettings()
}
