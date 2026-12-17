package com.go.rc.core.signal

// iOS 主控端的局域网发现随 B8 用 NWBrowser 实现（需要本地网络权限与 NSBonjourServices 声明）。（ADR-024：桌面先行）
actual fun platformLanNetwork(): LanNetwork? = null
