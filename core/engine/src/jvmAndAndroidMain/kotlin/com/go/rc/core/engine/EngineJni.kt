package com.go.rc.core.engine

import com.go.rc.core.log.LogLevel

/**
 * JNI 桥（native/engine/src/jni/engine_jni.cpp）。原生方法由 JNI_OnLoad 用 RegisterNatives 注册，
 * 类名、方法名和签名改动时两边必须同时改；Android 发布版的混淆规则见 androidApp/proguard-rules.pro。
 */
internal object EngineJni {
    @JvmStatic external fun apiVersion(): Int

    @JvmStatic external fun version(): String

    /** 成功返回耗时毫秒（≥ 0），失败返回 GORC_ERR_*（< 0）。 */
    @JvmStatic external fun datachannelLoopback(timeoutMs: Int): Int

    @JvmStatic external fun setLogLevel(
        minLevel: Int,
        enabled: Boolean,
    )

    @JvmStatic external fun secretSetDirectory(directory: String): Int

    @JvmStatic external fun secretPut(
        name: String,
        value: ByteArray,
    ): Int

    /** 结果码写入 status[0]；成功时返回内容，否则返回 null。 */
    @JvmStatic external fun secretGet(
        name: String,
        status: IntArray,
    ): ByteArray?

    @JvmStatic external fun secretDelete(name: String): Int

    /** 原生日志回调；消息按 UTF-8 字节传入，避开 JNI NewStringUTF 的 Modified UTF-8 限制。 */
    @JvmStatic
    fun onLog(
        level: Int,
        tag: String,
        message: ByteArray,
    ) {
        forwardEngineLog(level, tag, message.decodeToString())
    }
}

private object JniEngine : NativeEngine {
    override val apiVersion: Int get() = EngineJni.apiVersion()

    override val version: String get() = EngineJni.version()

    override fun datachannelLoopback(timeoutMillis: Int): Int = checkEngineResult(EngineJni.datachannelLoopback(timeoutMillis), "数据通道回环")

    override fun secretSetDirectory(directory: String) {
        checkEngineResult(EngineJni.secretSetDirectory(directory), "设置安全存储目录")
    }

    override fun secretPut(
        name: String,
        value: ByteArray,
    ) {
        checkEngineResult(EngineJni.secretPut(name, value), "写入安全存储 $name")
    }

    override fun secretGet(name: String): ByteArray? {
        val status = IntArray(1)
        val value = EngineJni.secretGet(name, status)
        if (status[0] == GORC_ERR_NOT_FOUND) return null
        checkEngineResult(status[0], "读取安全存储 $name")
        return value
    }

    override fun secretDelete(name: String) {
        checkEngineResult(EngineJni.secretDelete(name), "删除安全存储 $name")
    }
}

/** 平台实现：把 libgorc_engine 载入进程（Android 与桌面查找方式不同）。重复调用无副作用。 */
internal expect fun loadEngineLibrary()

internal actual fun loadPlatformEngine(): NativeEngine? {
    try {
        loadEngineLibrary()
    } catch (error: UnsatisfiedLinkError) {
        throw EngineUnavailableException("无法加载原生引擎 libgorc_engine：${error.message}", error)
    }
    return JniEngine
}

internal actual fun configurePlatformEngineLog(minLevel: LogLevel) {
    EngineJni.setLogLevel(minLevel.ordinal, true)
}
