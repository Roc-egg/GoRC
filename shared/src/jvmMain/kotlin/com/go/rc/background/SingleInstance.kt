package com.go.rc.background

import com.go.rc.core.log.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import kotlin.concurrent.thread

/**
 * 同一份数据只开一个应用：两个进程用同一个设备身份会互相把对方从服务器上顶下来。窗口收起后用户再点桌面图标很自然，
 * 这时叫已经在运行的那个把窗口显示出来，自己退出（ADR-038）。
 *
 * 用文件锁判断：进程怎么结束系统都会放开，不会留下打不开应用的死锁。叫醒用一个空文件，对方每半秒看一次。
 */
class SingleInstance private constructor(
    /** 要一直拿着，被回收时锁就放开了。 */
    @Suppress("unused") private val lock: AutoCloseable?,
    private val request: File,
) {
    /** 别的进程想打开应用时调用 [show]，在后台线程上。 */
    fun onRequest(show: () -> Unit) {
        if (lock == null) return
        thread(isDaemon = true, name = "gorc-single-instance") {
            while (true) {
                Thread.sleep(POLL_MILLIS)
                if (request.delete()) show()
            }
        }
    }

    internal fun release() {
        lock?.close()
    }

    companion object {
        /**
         * 已经有一个在运行时返回 null，本进程应当退出；[wake] 为 true 时先叫它显示窗口（登录后自动启动的不叫）。
         * 锁文件建不了（目录不可写）时不限制。
         */
        fun acquire(
            directory: File,
            wake: Boolean,
        ): SingleInstance? {
            val request = File(directory, "show-window")
            return try {
                directory.mkdirs()
                val file = RandomAccessFile(File(directory, "instance.lock"), "rw")
                val held =
                    try {
                        file.channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null // 同一个进程里已经锁过，只有测试里会遇到
                    }
                if (held == null) {
                    file.close()
                    if (wake) request.createNewFile()
                    null
                } else {
                    request.delete() // 上次没来得及处理的
                    SingleInstance(file, request)
                }
            } catch (e: IOException) {
                Log.w("background", e) { "判断不了是否已经在运行" }
                SingleInstance(null, request)
            }
        }

        private const val POLL_MILLIS = 500L
    }
}
