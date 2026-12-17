package com.go.rc.core.signal

// 鸿蒙主控端的局域网发现随 B8 用 @ohos.net.mdns 实现；鸿蒙被控在 V1.0 之后（ADR-021）。（ADR-024：桌面先行）
actual fun platformLanNetwork(): LanNetwork? = null
