package com.go.rc.core.engine

import com.go.rc.core.log.Log
import com.go.rc.core.log.LogLevel

/**
 * 绑定层期望的引擎 C API 版本，与 `native/engine/include/gorc/engine.h` 的 `GORC_ENGINE_API_VERSION` 一致。
 * 引擎做破坏性变更时两边同时递增；加载时不一致直接拒绝，避免带着错位的函数签名运行。
 */
const val EXPECTED_ENGINE_API_VERSION: Int = 1

/**
 * 原生引擎 libgorc_engine（docs/02 §4）的 Kotlin 入口。
 *
 * 只在 Android、iOS、鸿蒙、Windows、macOS 上存在；Web 端没有原生引擎，传输与媒体走浏览器 API。
 * 视频帧不经过这里（ADR-003），这里只有控制面调用。
 */
interface NativeEngine {
    /** 引擎编译时的 C API 版本。 */
    val apiVersion: Int

    /** 引擎语义版本，如 "0.1.0"。 */
    val version: String

    /**
     * 数据通道回环自检（Spike S1）：进程内两个 PeerConnection 在 127.0.0.1 上完成 ICE、DTLS、SCTP 握手并回显一条消息。
     *
     * 阻塞调用，不要在界面线程调用。成功返回耗时毫秒；失败抛出 [EngineException]。
     */
    fun datachannelLoopback(timeoutMillis: Int = 10_000): Int

    /**
     * 平台安全存储（engine.h 的 `gorc_secret_*`）：macOS 钥匙串、Windows DPAPI、鸿蒙 Asset Store Kit。
     * Android、iOS 上不可用（抛 [EngineException]，错误码 [GORC_ERR_NOT_SUPPORTED]），那里由 core:storage 直接调用系统接口。
     * 条目名只允许 `[A-Za-z0-9._-]`，长度 1–128。
     */
    fun secretSetDirectory(directory: String)

    fun secretPut(
        name: String,
        value: ByteArray,
    )

    /** 不存在时返回 null。 */
    fun secretGet(name: String): ByteArray?

    /** 不存在也视为成功。 */
    fun secretDelete(name: String)

    /** 操作系统 CSPRNG，单次最多 65536 字节（ADR-017：只经引擎调用 OpenSSL）。 */
    fun randomBytes(size: Int): ByteArray

    fun sha256(data: ByteArray): ByteArray

    /** 生成 Ed25519 密钥对；种子是唯一的机密，调用方存入安全存储并用完清零。 */
    fun ed25519Generate(): Ed25519KeyPair

    /** 由 32 字节种子计算 32 字节公钥。 */
    fun ed25519PublicKey(seed: ByteArray): ByteArray

    /** 纯 Ed25519 签名（RFC 8032，不预哈希），返回 64 字节。 */
    fun ed25519Sign(
        seed: ByteArray,
        message: ByteArray,
    ): ByteArray

    fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean

    /** 端到端加密握手用的原语（B3）。 */
    val crypto: EngineCrypto
}

/** Ed25519 密钥对：[seed] 为 32 字节私钥种子，[publicKey] 为 32 字节公钥。不实现 equals/toString，避免机密进日志。 */
class Ed25519KeyPair(
    val seed: ByteArray,
    val publicKey: ByteArray,
)

const val ED25519_SEED_LENGTH: Int = 32
const val ED25519_PUBLIC_KEY_LENGTH: Int = 32
const val ED25519_SIGNATURE_LENGTH: Int = 64
const val SHA256_LENGTH: Int = 32

/** 引擎调用前的长度校验：参数错误在 Kotlin 侧就以 [IllegalArgumentException] 报出，不进入原生代码。 */
internal fun requireLength(
    bytes: ByteArray,
    length: Int,
    what: String,
) {
    require(bytes.size == length) { "$what 应为 $length 字节，实际 ${bytes.size}" }
}

/** engine.h 的错误码中调用方需要区分处理的几个。 */
const val GORC_ERR_NOT_SUPPORTED: Int = -2
const val GORC_ERR_NOT_FOUND: Int = -5
const val GORC_ERR_BUFFER_TOO_SMALL: Int = -6
const val GORC_ERR_UNAVAILABLE: Int = -7

/** 引擎调用返回了错误码（engine.h 的 `GORC_ERR_*`）。 */
class EngineException(
    val code: Int,
    message: String,
) : Exception(message)

/** 找不到引擎库，或引擎与绑定层的 API 版本不一致。 */
class EngineUnavailableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 原生引擎的加载入口。 */
object Engines {
    /**
     * 加载并校验原生引擎，并把引擎日志接到 [Log]（tag 为 `engine/<模块>`），引擎日志级别跟随 [Log.minLevel]。
     *
     * 可以重复调用：库只加载一次，之后只刷新日志级别。Web 返回 null。
     *
     * @throws EngineUnavailableException 找不到引擎库，或 API 版本与 [EXPECTED_ENGINE_API_VERSION] 不一致。
     */
    fun load(): NativeEngine? {
        val engine = loadPlatformEngine() ?: return null
        if (engine.apiVersion != EXPECTED_ENGINE_API_VERSION) {
            throw EngineUnavailableException(
                "引擎 C API 版本为 ${engine.apiVersion}，绑定层需要 $EXPECTED_ENGINE_API_VERSION：请重新编译原生引擎（tools/native/build.sh）",
            )
        }
        configurePlatformEngineLog(Log.minLevel)
        return engine
    }
}

/** 平台实现：加载引擎库并返回绑定对象；没有原生引擎的平台返回 null。 */
internal expect fun loadPlatformEngine(): NativeEngine?

/** 平台实现：开启引擎日志回调并设置最低级别。 */
internal expect fun configurePlatformEngineLog(minLevel: LogLevel)

/** 把引擎回调的日志转给 [Log]。级别数值与 engine.h 的 `GORC_LOG_*` 一致。 */
internal fun forwardEngineLog(
    level: Int,
    tag: String,
    message: String,
) {
    val logLevel = LogLevel.entries.getOrNull(level) ?: LogLevel.WARN
    Log.log(logLevel, "engine/$tag", message)
}

/** 引擎返回值 < 0 时转换为异常；≥ 0 原样返回。 */
internal fun checkEngineResult(
    result: Int,
    operation: String,
): Int {
    if (result >= 0) return result
    val reason =
        when (result) {
            -1 -> "参数无效"
            -2 -> "当前平台不支持"
            -3 -> "引擎内部错误"
            -4 -> "超时"
            -5 -> "未找到"
            -6 -> "缓冲区不足"
            -7 -> "系统安全存储暂不可用"
            -8 -> "认证失败"
            else -> "未知错误"
        }
    throw EngineException(result, "$operation 失败：$reason（$result）")
}
