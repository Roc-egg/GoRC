package com.go.rc.core.engine

import android.media.AudioRecord
import android.os.Build
import android.os.Process
import kotlin.concurrent.thread

/**
 * 宿主提供的声音采集（AudioPlaybackCapture，ADR-045）：截取别的应用正在播放的声音，借用共享屏幕的授权。
 * 方法在会话线程上调用，实现必须线程安全、不抛异常。
 */
interface AndroidAudioHost {
    /** 系统把截取播放的声音也归在“录制音频”里，要用户允许；没有允许时弹出授权（每次会话只弹一次），不等待。 */
    fun hasPermission(request: Boolean): Boolean

    /** 建好还没有开始的录音：48 kHz、双声道、float。没有在共享屏幕或系统不给时为 null。 */
    fun createRecord(bufferBytes: Int): AudioRecord?
}

/**
 * 原生引擎与 [AndroidAudioHost] 之间的桥：一个线程把声音读出来送进引擎，编码与发送都在引擎里。
 * 方法由 native/engine/src/platform/android/audio_android.cpp 按名字与签名回调，不能混淆或移除。
 */
object AndroidAudioCapture {
    /** 宿主在创建共享界面之前设置；为 null 时（如引擎的设备测试）不能传声音。 */
    @Volatile
    var host: AndroidAudioHost? = null

    private class Running(
        val record: AudioRecord,
    ) {
        @Volatile
        var stopping = false
        var reader: Thread? = null
    }

    private var running: Running? = null

    /** 1 能、0 不能：系统从 Android 10 起才有。 */
    @JvmStatic
    fun supported(): Int = if (host != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) 1 else 0

    /** 引擎的 GORC_OK（0）或错误码。 */
    @JvmStatic
    @Synchronized
    fun start(): Int {
        val host = host ?: return GORC_ERR_NOT_SUPPORTED
        if (supported() != 1) return GORC_ERR_NOT_SUPPORTED
        if (!host.hasPermission(request = true)) return GORC_ERR_PERMISSION_DENIED
        stop()
        val record = host.createRecord(FRAME_SAMPLES * CHANNELS * Float.SIZE_BYTES * BUFFERED_FRAMES) ?: return GORC_ERR_UNAVAILABLE
        try {
            record.startRecording()
        } catch (_: IllegalStateException) {
            record.release()
            return GORC_ERR_UNAVAILABLE
        }
        running = Running(record).also { it.reader = thread(name = "audio-capture") { read(it) } }
        return 0
    }

    @JvmStatic
    @Synchronized
    fun stop(): Int {
        val current = running ?: return 0
        running = null
        current.stopping = true
        // 让正在等数据的 read 返回；释放要等读取线程不再用它。
        runCatching { current.record.stop() }
        current.reader?.join()
        current.record.release()
        return 0
    }

    private fun read(current: Running) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val samples = FloatArray(FRAME_SAMPLES * CHANNELS)
        while (!current.stopping) {
            val count = current.record.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
            // 用户在系统里停止了共享：授权失效，会话随后会结束。
            if (count < 0) return
            if (count > 0) feed(samples, count / CHANNELS)
        }
    }

    @JvmStatic
    private external fun feed(
        samples: FloatArray,
        frames: Int,
    )

    /** 10 ms，每声道。 */
    private const val FRAME_SAMPLES = 480
    private const val CHANNELS = 2

    /** 系统缓冲留 80 ms：读取线程偶尔晚一点也不丢。 */
    private const val BUFFERED_FRAMES = 8
}
