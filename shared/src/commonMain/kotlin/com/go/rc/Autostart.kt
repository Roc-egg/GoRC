package com.go.rc

/**
 * 登录系统后自动启动（docs/01 §8.5），由桌面宿主提供。状态只以系统里的登记为准，不另存进设置：用户可能在系统设置、
 * 任务管理器里关掉它，两处各记一份就会对不上。
 */
interface Autostart {
    suspend fun isEnabled(): Boolean

    /** 返回改动之后的实际状态；系统没有让改时与 [enabled] 不同。 */
    suspend fun setEnabled(enabled: Boolean): Boolean
}
