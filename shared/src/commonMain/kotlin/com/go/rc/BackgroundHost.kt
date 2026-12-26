package com.go.rc

import kotlinx.coroutines.flow.StateFlow

/**
 * 关闭窗口后应用留在后台、照常可以被连接的宿主（桌面，ADR-038）。其他平台由系统决定应用在后台做什么，为 null。
 */
interface BackgroundHost {
    /** 窗口正显示着。收起后界面看不到了，主控会话随之结束；被控会话不受影响。 */
    val windowShown: StateFlow<Boolean>

    /** 设置里的“关闭窗口后继续运行”；读到设置之前按打开处理。 */
    fun setKeepRunning(keep: Boolean)

    /** 有事要用户处理（对方在等确认）：把窗口显示到最前面。 */
    fun bringToFront()
}
