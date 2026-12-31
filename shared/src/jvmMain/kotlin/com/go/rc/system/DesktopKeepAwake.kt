package com.go.rc.system

import com.go.rc.KeepAwake
import com.go.rc.core.engine.EngineRtc
import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.loadRtc

/** 桌面由引擎向系统登记（ADR-046），应用退出后系统自动放开。 */
class DesktopKeepAwake : KeepAwake {
    private val engine: EngineRtc? by lazy { runCatching { Engines.loadRtc() }.getOrNull() }

    override fun set(enabled: Boolean): Boolean = engine?.setKeepAwake(enabled) == true
}
