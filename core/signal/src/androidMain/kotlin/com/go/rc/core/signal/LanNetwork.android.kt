package com.go.rc.core.signal

// Android 主控端的局域网发现随 B8 用 NsdManager 实现；Android 被控在 B9。（ADR-024：桌面先行）
actual fun platformLanNetwork(): LanNetwork? = null
