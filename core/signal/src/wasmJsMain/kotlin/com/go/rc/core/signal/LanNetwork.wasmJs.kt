package com.go.rc.core.signal

// 浏览器不能监听端口，也没有 mDNS 接口，只能经服务器连接。（ADR-024：桌面先行）
actual fun platformLanNetwork(): LanNetwork? = null
