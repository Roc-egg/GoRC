package com.go.rc

/** 不让电脑自己睡眠（ADR-046），由桌面宿主提供；其他平台没有这一项。 */
interface KeepAwake {
    /** 只在接着电源时起作用，插拔电源后要再调用一次。做不到（没有相应服务的 Linux 桌面）时返回 false。 */
    fun set(enabled: Boolean): Boolean
}

/** 没人在旁边时会让电脑连不上的设置（设置页“无人值守”最下面一行）。 */
internal enum class UnattendedProblem {
    /** 开机后不会自动启动：重启一次就连不上了。 */
    NOT_STARTED_WITH_SYSTEM,

    /** 关掉窗口就退出。 */
    QUITS_WITH_WINDOW,

    /** 电脑会自己睡眠。 */
    SLEEPS,
}

/** 按后果的先后列出一个；null 的项本机没有，不算。 */
internal fun unattendedProblem(
    autostart: Boolean?,
    keepRunning: Boolean?,
    keepAwake: Boolean?,
): UnattendedProblem? =
    when {
        autostart == false -> UnattendedProblem.NOT_STARTED_WITH_SYSTEM
        keepRunning == false -> UnattendedProblem.QUITS_WITH_WINDOW
        keepAwake == false -> UnattendedProblem.SLEEPS
        else -> null
    }
