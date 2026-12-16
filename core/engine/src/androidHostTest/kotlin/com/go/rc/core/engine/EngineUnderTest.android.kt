package com.go.rc.core.engine

// Android 主机测试跑在电脑的 JVM 上，没有 Android 版 libgorc_engine.so；真机验证见 docs/reports/B1。
actual fun engineUnderTest(): NativeEngine? = null
