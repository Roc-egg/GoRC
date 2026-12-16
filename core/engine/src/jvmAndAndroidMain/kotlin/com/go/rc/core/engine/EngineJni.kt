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

    @JvmStatic external fun random(out: ByteArray): Int

    @JvmStatic external fun sha256(
        data: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun ed25519Generate(
        seedOut: ByteArray,
        publicKeyOut: ByteArray,
    ): Int

    @JvmStatic external fun ed25519PublicKey(
        seed: ByteArray,
        publicKeyOut: ByteArray,
    ): Int

    @JvmStatic external fun ed25519Sign(
        seed: ByteArray,
        message: ByteArray,
        signatureOut: ByteArray,
    ): Int

    /** 有效返回 1，无效 0，参数错误为负数。 */
    @JvmStatic external fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Int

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

    override val crypto: EngineCrypto get() = JniEngineCrypto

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

    override fun randomBytes(size: Int): ByteArray {
        require(size in 0..65_536) { "随机数长度超出范围：$size" }
        return ByteArray(size).also { checkEngineResult(EngineJni.random(it), "生成随机数") }
    }

    override fun sha256(data: ByteArray): ByteArray =
        ByteArray(SHA256_LENGTH).also { checkEngineResult(EngineJni.sha256(data, it), "SHA-256") }

    override fun ed25519Generate(): Ed25519KeyPair {
        val seed = ByteArray(ED25519_SEED_LENGTH)
        val publicKey = ByteArray(ED25519_PUBLIC_KEY_LENGTH)
        checkEngineResult(EngineJni.ed25519Generate(seed, publicKey), "生成 Ed25519 密钥")
        return Ed25519KeyPair(seed, publicKey)
    }

    override fun ed25519PublicKey(seed: ByteArray): ByteArray {
        requireLength(seed, ED25519_SEED_LENGTH, "Ed25519 种子")
        return ByteArray(ED25519_PUBLIC_KEY_LENGTH).also {
            checkEngineResult(EngineJni.ed25519PublicKey(seed, it), "计算 Ed25519 公钥")
        }
    }

    override fun ed25519Sign(
        seed: ByteArray,
        message: ByteArray,
    ): ByteArray {
        requireLength(seed, ED25519_SEED_LENGTH, "Ed25519 种子")
        return ByteArray(ED25519_SIGNATURE_LENGTH).also {
            checkEngineResult(EngineJni.ed25519Sign(seed, message, it), "Ed25519 签名")
        }
    }

    override fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (publicKey.size != ED25519_PUBLIC_KEY_LENGTH || signature.size != ED25519_SIGNATURE_LENGTH) return false
        return checkEngineResult(EngineJni.ed25519Verify(publicKey, message, signature), "Ed25519 验证") == 1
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
