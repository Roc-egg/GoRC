package com.go.rc.core.signal

// Android 的局域网发现要用应用上下文（NsdManager），由宿主创建 AndroidLanNetwork 后经 AppEnvironment 交给共享代码；
// 这里没有上下文，返回 null。Android 被控（监听与发布）在 B9。
actual fun platformLanNetwork(): LanNetwork? = null
