package com.go.rc.core.rtc

// Web 主控端的 RTCPeerConnection 实现在 B8（docs/02 §3.6）；在那之前 Web 不能发起会话。
actual fun platformRtcEngine(): RtcEngine? = null
