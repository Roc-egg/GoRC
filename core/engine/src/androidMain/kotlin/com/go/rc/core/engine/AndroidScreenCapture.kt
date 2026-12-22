package com.go.rc.core.engine

import android.view.Surface

/** 屏幕当前方向下的像素尺寸、刷新率与系统缩放（百分比，160 dpi 为 100）。 */
data class AndroidScreenGeometry(
    val width: Int,
    val height: Int,
    val refreshRate: Int,
    val scalePercent: Int,
)

/**
 * 宿主提供的屏幕采集（MediaProjection，ADR-026）。方法会在引擎的采集线程与会话线程上调用，实现必须线程安全、不抛异常。
 */
interface AndroidScreenHost {
    /** 用户已允许且正在共享屏幕；每次会话都要重新允许。 */
    val isCapturing: Boolean

    /** 弹出系统的共享屏幕授权；用户答复后 [isCapturing] 变化。不等待。 */
    fun requestCapture()

    /** 屏幕尺寸；没有在共享时为 null。 */
    fun geometry(): AndroidScreenGeometry?

    /** 把虚拟显示器的输出改为 [surface]（编码器的输入面，尺寸 [width]×[height]）。 */
    fun attach(
        surface: Surface,
        width: Int,
        height: Int,
    ): Boolean

    /** 摘下输出面：返回后不再往它写。 */
    fun detach()
}

/**
 * 原生引擎与 [AndroidScreenHost] 之间的桥：引擎建好编码器的输入 Surface 后挂到虚拟显示器上，视频帧不经过 Kotlin（ADR-003）。
 * 方法由 native/engine/src/platform/android/screen_capture_jni.cpp 按名字与签名回调，不能混淆或移除。
 */
object AndroidScreenCapture {
    /** 宿主在创建共享界面之前设置；为 null 时（如引擎的设备测试）本机不能被控。 */
    @Volatile
    var host: AndroidScreenHost? = null

    /** 1 正在共享、0 没有、-1 宿主没有提供采集。 */
    @JvmStatic
    fun state(request: Boolean): Int {
        val host = host ?: return -1
        if (host.isCapturing) return 1
        if (request) host.requestCapture()
        return 0
    }

    @JvmStatic
    fun geometry(out: IntArray): Boolean {
        val geometry = host?.geometry() ?: return false
        out[0] = geometry.width
        out[1] = geometry.height
        out[2] = geometry.refreshRate
        out[3] = geometry.scalePercent
        return true
    }

    @JvmStatic
    fun attach(
        surface: Surface,
        width: Int,
        height: Int,
    ): Boolean = host?.attach(surface, width, height) ?: false

    @JvmStatic
    fun detach() {
        host?.detach()
    }
}
