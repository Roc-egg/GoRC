package com.go.rc

import com.go.rc.controlled.ScreenShareHost
import com.go.rc.core.log.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * iOS 27 起在主应用里采集屏幕（ADR-032）。ScreenCaptureKit 只有 iOS 27 的 SDK 才有、Kotlin 还没有它的绑定，所以由 Swift 实现
 * （iosApp 的 ScreenCapturer.swift），画面也由它直接送进引擎。方法都在主线程上调用。
 */
interface IosScreenCapturer {
    /** 弹出系统的共享窗口；用户选好后开始采集，结果经 [listener] 告知。已经在采集时什么也不做。 */
    fun present(listener: IosScreenCaptureListener)

    /** 停止采集，或收起还没有答复的窗口。 */
    fun stop()
}

/** 采集的结果；可以从任意线程调用。 */
interface IosScreenCaptureListener {
    fun onStarted()

    /** 用户关掉了系统窗口，没有共享。 */
    fun onCancelled()

    /** 用户从系统里停止了共享，或系统中止了它。 */
    fun onStopped()

    /** 画面的方向或尺寸变了，[description] 只有数字，记进日志：各机型标注得不一样，方向不对时要靠它查。 */
    fun onLayout(description: String)
}

/**
 * 有人连上来就弹出系统的共享窗口；应用声明了 `screen-capture` 后台模式，共享期间切到别的应用不会被挂起。
 * 应用外的提示是系统的共享指示，应用关不掉，不另做浮条；只传文件时不共享屏幕，也就只能停在应用里，提示条一直看得到。
 */
internal class IosScreenShareHost(
    private val capturer: IosScreenCapturer,
) : ScreenShareHost,
    IosScreenCaptureListener {
    private val log = Logger("host")
    private val mutableDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override val disconnectRequests: Flow<Unit> = mutableDisconnects.asSharedFlow()

    override fun onSessionChanged(
        peerName: String?,
        filesOnly: Boolean,
    ) = onMain {
        when {
            peerName == null -> capturer.stop()

            // 只传文件（ADR-042）：不看屏幕，不去申请共享。没有共享时切到别的应用很快会被系统暂停，要停在 GoRC。
            filesOnly -> Unit

            else -> capturer.present(this)
        }
    }

    override fun requestScreenCapture() = onMain { capturer.present(this) }

    override fun onStarted() = log.i { "开始共享屏幕" }

    override fun onCancelled() = log.i { "用户没有允许共享屏幕" }

    override fun onStopped() {
        log.i { "屏幕共享已被停止，结束会话" }
        mutableDisconnects.tryEmit(Unit)
    }

    override fun onLayout(description: String) = log.i { description }

    private fun onMain(block: () -> Unit) = dispatch_async(dispatch_get_main_queue(), block)
}
