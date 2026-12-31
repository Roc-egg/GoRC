package com.go.rc.android

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import androidx.annotation.RequiresApi
import com.go.rc.core.engine.AndroidScreenGeometry
import com.go.rc.core.log.Logger
import kotlin.math.roundToInt

/**
 * 一次屏幕共享：MediaProjection 与它唯一的虚拟显示器。
 *
 * Android 14 起一次授权只能创建一个虚拟显示器，所以旋转、换画质、断线重连时都沿用它，只换尺寸和输出面。
 * 引擎的采集线程与主线程都会调用，状态在 [lock] 下读写。
 */
internal class ScreenProjection(
    context: Context,
    private val handler: Handler,
    /** 系统或用户停止了共享（不是我们自己调用 [stop]），在主线程上回调。 */
    private val onStopped: () -> Unit,
) {
    private val log = Logger("host")
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val lock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    val active: Boolean get() = synchronized(lock) { projection != null }

    fun start(next: MediaProjection) {
        next.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    if (release(next)) onStopped()
                }
            },
            handler,
        )
        synchronized(lock) { projection = next }
    }

    fun stop() {
        val stopping = synchronized(lock) { projection } ?: return
        release(stopping)
        stopping.stop()
    }

    /** 收回 [target] 的资源；已经收回过（或已被新的共享取代）返回 false。 */
    private fun release(target: MediaProjection): Boolean =
        synchronized(lock) {
            if (projection !== target) return false
            projection = null
            virtualDisplay?.release()
            virtualDisplay = null
            true
        }

    fun geometry(): AndroidScreenGeometry? {
        if (!active) return null
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val metrics = display.realMetrics()
        return AndroidScreenGeometry(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            refreshRate = display.refreshRate.roundToInt(),
            scalePercent = metrics.densityDpi * 100 / DisplayMetrics.DENSITY_DEFAULT,
        )
    }

    fun attach(
        surface: Surface,
        width: Int,
        height: Int,
    ): Boolean =
        synchronized(lock) {
            val source = projection ?: return false
            val density = displays.getDisplay(Display.DEFAULT_DISPLAY)?.realMetrics()?.densityDpi ?: DisplayMetrics.DENSITY_DEFAULT
            try {
                val existing = virtualDisplay
                if (existing != null) {
                    existing.resize(width, height, density)
                    existing.surface = surface
                } else {
                    virtualDisplay =
                        source.createVirtualDisplay(
                            "GoRC",
                            width,
                            height,
                            density,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface,
                            null,
                            handler,
                        )
                }
                virtualDisplay != null
            } catch (e: RuntimeException) {
                // 用户恰好在这时停止了共享：授权失效，系统抛 SecurityException 或 IllegalStateException。
                log.w(e) { "无法创建虚拟显示器" }
                false
            }
        }

    fun detach() {
        synchronized(lock) { virtualDisplay?.surface = null }
    }

    /**
     * 截取别的应用播放的声音（ADR-045）。只能截媒体、游戏与没有说明用途的；通话与声明了不让截取的应用系统不给。
     * 没有在共享屏幕、用户没有允许录制音频时为 null。
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission") // 调用前查过；中途被收回时会抛 SecurityException，下面接住
    fun audioRecord(bufferBytes: Int): AudioRecord? =
        synchronized(lock) {
            val source = projection ?: return null
            try {
                val playback =
                    AudioPlaybackCaptureConfiguration
                        .Builder(source)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                val format =
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                AudioRecord
                    .Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setAudioPlaybackCaptureConfig(playback)
                    .build()
            } catch (e: RuntimeException) {
                log.w(e) { "无法截取播放的声音" }
                null
            }
        }

    private companion object {
        const val SAMPLE_RATE = 48_000
    }
}

/** 当前方向下整块屏幕的像素尺寸（含系统栏）。 */
@Suppress("DEPRECATION") // 新接口 WindowMetrics 要界面上下文，这里只有应用上下文；getRealMetrics 在所有版本都返回整块屏幕。
internal fun Display.realMetrics(): DisplayMetrics = DisplayMetrics().also(::getRealMetrics)
