package com.go.rc.core.rtc

// iOS 模拟器测试把引擎静态链接进测试程序，一定能加载。
actual fun rtcEngineUnderTest(): RtcEngine? = platformRtcEngine()
