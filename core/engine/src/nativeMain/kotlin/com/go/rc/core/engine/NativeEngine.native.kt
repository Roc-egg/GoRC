package com.go.rc.core.engine

import com.go.rc.core.engine.cinterop.gorc_diag_datachannel_loopback
import com.go.rc.core.engine.cinterop.gorc_engine_api_version
import com.go.rc.core.engine.cinterop.gorc_engine_version
import com.go.rc.core.engine.cinterop.gorc_secret_delete
import com.go.rc.core.engine.cinterop.gorc_secret_get
import com.go.rc.core.engine.cinterop.gorc_secret_put
import com.go.rc.core.engine.cinterop.gorc_secret_set_directory
import com.go.rc.core.engine.cinterop.gorc_set_log_callback
import com.go.rc.core.log.LogLevel
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.size_tVar

// iOS 把引擎静态链接进 Shared.framework，鸿蒙链接 libgorc_engine.so；两者都经 cinterop 直接调用 C API。
@OptIn(ExperimentalForeignApi::class)
private object CinteropEngine : NativeEngine {
    override val apiVersion: Int get() = gorc_engine_api_version()

    override val version: String get() = gorc_engine_version()?.toKString().orEmpty()

    override fun datachannelLoopback(timeoutMillis: Int): Int =
        memScoped {
            val elapsed = alloc<IntVar>()
            checkEngineResult(gorc_diag_datachannel_loopback(timeoutMillis, elapsed.ptr), "数据通道回环")
            elapsed.value
        }

    override fun secretSetDirectory(directory: String) {
        checkEngineResult(gorc_secret_set_directory(directory), "设置安全存储目录")
    }

    override fun secretPut(
        name: String,
        value: ByteArray,
    ) {
        val result =
            if (value.isEmpty()) {
                gorc_secret_put(name, null, 0u)
            } else {
                value.usePinned { gorc_secret_put(name, it.addressOf(0).reinterpret(), value.size.convert()) }
            }
        checkEngineResult(result, "写入安全存储 $name")
    }

    // 先查长度再读：机密很短，两次系统调用的代价可以忽略，换来不用猜缓冲区大小。
    override fun secretGet(name: String): ByteArray? =
        memScoped {
            val length = alloc<size_tVar>()
            length.value = 0u
            val probe = gorc_secret_get(name, null, length.ptr)
            if (probe == GORC_ERR_NOT_FOUND) return@memScoped null
            if (probe != GORC_ERR_BUFFER_TOO_SMALL) checkEngineResult(probe, "读取安全存储 $name")
            val value = ByteArray(length.value.toInt())
            if (value.isEmpty()) return@memScoped value
            val result = value.usePinned { gorc_secret_get(name, it.addressOf(0).reinterpret(), length.ptr) }
            if (result == GORC_ERR_NOT_FOUND) return@memScoped null
            checkEngineResult(result, "读取安全存储 $name")
            value.copyOf(length.value.toInt())
        }

    override fun secretDelete(name: String) {
        checkEngineResult(gorc_secret_delete(name), "删除安全存储 $name")
    }
}

internal actual fun loadPlatformEngine(): NativeEngine? = CinteropEngine

// 回调在引擎线程上触发；Kotlin/Native 会自动把外来线程登记到运行时。
@OptIn(ExperimentalForeignApi::class)
private val logCallback =
    staticCFunction { level: Int, tag: CPointer<ByteVar>?, message: CPointer<ByteVar>?, _: COpaquePointer? ->
        forwardEngineLog(level, tag?.toKString().orEmpty(), message?.toKString().orEmpty())
    }

@OptIn(ExperimentalForeignApi::class)
internal actual fun configurePlatformEngineLog(minLevel: LogLevel) {
    gorc_set_log_callback(logCallback, null, minLevel.ordinal)
}
