package com.go.rc

/**
 * 登录系统后自动启动（docs/01 §8.5），由桌面宿主提供。状态只以系统里的登记为准，不另存进设置：用户可能在系统设置、
 * 任务管理器里关掉它，两处各记一份就会对不上。
 */
interface Autostart {
    /** 默认打开。临时放着用的（Windows 免安装版）不默认打开，用户可以自己打开。 */
    val onByDefault: Boolean

    suspend fun isEnabled(): Boolean

    /** 返回改动之后的实际状态；系统没有让改时与 [enabled] 不同。 */
    suspend fun setEnabled(enabled: Boolean): Boolean
}

/**
 * 第一次启动时按默认打开自启动，返回更新后的设置。只做一次：之后用户在应用或系统设置里关掉，都不会再被打开。
 * 没有登记成功时下次启动再试。
 */
internal suspend fun applyAutostartDefault(
    settings: AppSettings,
    autostart: Autostart?,
): AppSettings {
    if (autostart == null || settings.autostartDecided) return settings
    return if (!autostart.onByDefault || autostart.setEnabled(true)) settings.copy(autostartDecided = true) else settings
}
