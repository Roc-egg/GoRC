package com.go.rc.core.rtc

// Android 主机测试跑在电脑的 JVM 上，没有 Android 版 libgorc_engine.so。
actual fun rtcEngineUnderTest(): RtcEngine? = null
