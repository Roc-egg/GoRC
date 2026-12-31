package com.go.rc.core.crypto

/**
 * SPAKE2+（RFC 9383）口令认证，密码套件 `SPAKE2+-P256-SHA256-HKDF-SHA256-HMAC-SHA256`（docs/03 §6.2）。
 *
 * 这里只编排协议：转录 TT 的拼接、密钥派生顺序与确认值校验；P-256 点运算、哈希、HKDF、HMAC 都经 [CryptoProvider]
 * 调用（ADR-017），Kotlin 里不实现任何密码算法。主控端是证明方（[Spake2PlusProver]），被控端是验证方（[Spake2PlusVerifier]）。
 *
 * 为什么用 SPAKE2+ 而不是直接比对口令：线路上没有任何可离线爆破的材料，被控端也只保存验证值（w0、L），不保存口令与 w1。
 */
object Spake2Plus {
    /** SPAKE2+ 上下文前缀（docs/03 §6.2），后接 16 字节 sessionId。 */
    const val CONTEXT_PREFIX: String = "GoRC-SPAKE2+-v1"

    /** sessionId 的长度（字节）。 */
    const val SESSION_ID_SIZE: Int = 16

    const val SCALAR_SIZE: Int = 32
    const val POINT_SIZE: Int = 65

    /** RFC 9383 §4 给出的 P-256 常量 M，这里展开为 SEC1 非压缩格式（与附录 C 转录中的编码一致）。 */
    internal val M: ByteArray =
        (
            "04886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f" +
                "5ff355163e43ce224e0b0e65ff02ac8e5c7be09419c785e0ca547d55a12e2d20"
        ).hexToBytes()

    /** RFC 9383 §4 给出的 P-256 常量 N（SEC1 非压缩格式）。 */
    internal val N: ByteArray =
        (
            "04d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49" +
                "07d60aa6bfade45008a636337f5168c64d9bd36034808cd564490b1e656edbe7"
        ).hexToBytes()

    private val CONFIRMATION_KEYS_INFO = "ConfirmationKeys".encodeToByteArray()
    private val SHARED_KEY_INFO = "SharedKey".encodeToByteArray()

    /** 握手上下文：`"GoRC-SPAKE2+-v1" ‖ sessionId`；把 sessionId 绑进转录，一次握手的消息不能挪到另一次。 */
    fun context(sessionId: ByteArray): ByteArray {
        require(sessionId.size == SESSION_ID_SIZE) { "sessionId 应为 $SESSION_ID_SIZE 字节" }
        return CONTEXT_PREFIX.encodeToByteArray() + sessionId
    }

    /**
     * 注册（被控端生成临时密码或设置固定密码时）：`w0s ‖ w1s = Argon2id(password, salt)`，保存 salt、参数、w0 与 L = w1·P。
     * 口令字节由调用方准备（临时密码先经 [AccessPassword.normalizeTemporary]），用完由调用方清零。阻塞，不要在界面线程调用。
     */
    fun register(
        crypto: CryptoProvider,
        password: ByteArray,
        params: Argon2Params = Argon2Params.DEFAULT,
        salt: ByteArray = crypto.randomBytes(Argon2Params.SALT_SIZE),
    ): PasswordVerifier {
        val secrets = deriveProverSecrets(crypto, password, salt, params)
        try {
            return PasswordVerifier(salt.copyOf(), params, secrets.w0.copyOf(), crypto.p256MulBase(secrets.w1))
        } finally {
            secrets.destroy()
        }
    }

    /** 主控端由口令与被控端给出的 salt、参数派生 (w0, w1)。阻塞，不要在界面线程调用。 */
    fun deriveProverSecrets(
        crypto: CryptoProvider,
        password: ByteArray,
        salt: ByteArray,
        params: Argon2Params,
    ): ProverSecrets {
        val output = crypto.argon2id(password, salt, params.memoryKiB, params.iterations, params.parallelism, Argon2Params.OUTPUT_SIZE)
        val half = Argon2Params.OUTPUT_SIZE / 2
        val w0s = output.copyOfRange(0, half)
        val w1s = output.copyOfRange(half, Argon2Params.OUTPUT_SIZE)
        try {
            // 每半 40 字节 = 256 + 64 位，取模偏差不超过 2^-64（RFC 9383 §3.2）。
            return ProverSecrets(crypto.p256ScalarReduce(w0s), crypto.p256ScalarReduce(w1s))
        } finally {
            output.fill(0)
            w0s.fill(0)
            w1s.fill(0)
        }
    }

    /**
     * 转录 TT（RFC 9383 §3.3）：每项前加 8 字节小端长度。
     */
    internal fun transcript(
        context: ByteArray,
        idProver: ByteArray,
        idVerifier: ByteArray,
        shareP: ByteArray,
        shareV: ByteArray,
        z: ByteArray,
        v: ByteArray,
        w0: ByteArray,
    ): ByteArray {
        val parts = listOf(context, idProver, idVerifier, M, N, shareP, shareV, z, v, w0)
        val out = ByteArray(parts.sumOf { LENGTH_PREFIX_SIZE + it.size })
        var offset = 0
        for (part in parts) {
            var length = part.size.toLong()
            repeat(LENGTH_PREFIX_SIZE) {
                out[offset++] = (length and 0xFF).toByte()
                length = length ushr 8
            }
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    /** RFC 9383 §3.4 的密钥派生；返回值里的密钥用完调用 [KeySchedule.destroy]。 */
    internal fun keySchedule(
        crypto: CryptoProvider,
        transcript: ByteArray,
    ): KeySchedule {
        val main = crypto.sha256(transcript)
        val confirmation = crypto.hkdfSha256(main, ByteArray(0), CONFIRMATION_KEYS_INFO, 2 * HASH_SIZE)
        val shared = crypto.hkdfSha256(main, ByteArray(0), SHARED_KEY_INFO, HASH_SIZE)
        val keys =
            KeySchedule(
                main = main,
                confirmP = confirmation.copyOfRange(0, HASH_SIZE),
                confirmV = confirmation.copyOfRange(HASH_SIZE, 2 * HASH_SIZE),
                shared = shared,
            )
        confirmation.fill(0)
        return keys
    }

    internal class KeySchedule(
        val main: ByteArray,
        val confirmP: ByteArray,
        val confirmV: ByteArray,
        val shared: ByteArray,
    ) {
        fun destroy() {
            main.fill(0)
            confirmP.fill(0)
            confirmV.fill(0)
            shared.fill(0)
        }
    }

    private const val LENGTH_PREFIX_SIZE = 8
    private const val HASH_SIZE = 32
}

/**
 * Argon2id 口令派生参数（docs/03 §6.2）：m = 19456 KiB、t = 2、p = 1，输出 80 字节。
 */
data class Argon2Params(
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
) {
    /**
     * 主控端接受的参数上限：参数由被控端在 pake-params 里给出，恶意被控端不能借此让主控端耗尽内存或长时间卡住。
     */
    val isAcceptable: Boolean
        get() =
            memoryKiB in MIN_MEMORY_KIB..MAX_MEMORY_KIB && iterations in 1..MAX_ITERATIONS &&
                parallelism in 1..MAX_PARALLELISM && memoryKiB >= 8 * parallelism

    companion object {
        val DEFAULT: Argon2Params = Argon2Params(memoryKiB = 19_456, iterations = 2, parallelism = 1)

        /** KdfParams.algorithm 的取值。 */
        const val ALGORITHM: String = "argon2id"

        const val SALT_SIZE: Int = 16
        const val OUTPUT_SIZE: Int = 80

        private const val MIN_MEMORY_KIB = 8
        private const val MAX_MEMORY_KIB = 256 * 1024
        private const val MAX_ITERATIONS = 10
        private const val MAX_PARALLELISM = 4
    }
}

/**
 * 被控端的口令验证值：salt、参数、w0 与 L = w1·P。不含口令与 w1，只在内存中保存，更换口令或退出时 [destroy]。
 */
class PasswordVerifier internal constructor(
    val salt: ByteArray,
    val params: Argon2Params,
    internal val w0: ByteArray,
    internal val registrationRecord: ByteArray,
) {
    /** 独立副本：握手进行中口令被刷新（原对象被清零）也不影响这次握手。 */
    fun copy(): PasswordVerifier = PasswordVerifier(salt.copyOf(), params, w0.copyOf(), registrationRecord.copyOf())

    fun destroy() {
        w0.fill(0)
        registrationRecord.fill(0)
    }

    /** 固定密码的验证值要存进系统安全存储（ADR-046）；[decode] 读回。用完由调用方清零。 */
    fun encode(): ByteArray {
        val header = byteArrayOf(FORMAT, salt.size.toByte())
        return header + int(params.memoryKiB) + int(params.iterations) + int(params.parallelism) + salt + w0 + registrationRecord
    }

    companion object {
        private const val FORMAT: Byte = 1
        private const val HEADER_SIZE = 2 + 3 * 4

        /** 不认识的格式、长度不对或参数超出范围时返回 null。 */
        fun decode(bytes: ByteArray): PasswordVerifier? {
            if (bytes.size < HEADER_SIZE || bytes[0] != FORMAT) return null
            val salt = HEADER_SIZE + bytes[1].toInt()
            if (bytes[1] <= 0 || bytes.size != salt + Spake2Plus.SCALAR_SIZE + Spake2Plus.POINT_SIZE) return null
            val params = Argon2Params(int(bytes, 2), int(bytes, 6), int(bytes, 10))
            if (!params.isAcceptable) return null
            val w0 = salt + Spake2Plus.SCALAR_SIZE
            return PasswordVerifier(
                bytes.copyOfRange(HEADER_SIZE, salt),
                params,
                bytes.copyOfRange(salt, w0),
                bytes.copyOfRange(w0, bytes.size),
            )
        }

        private fun int(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

        private fun int(
            bytes: ByteArray,
            at: Int,
        ) = (0 until 4).fold(0) { value, i -> (value shl 8) or (bytes[at + i].toInt() and 0xFF) }
    }
}

/** 主控端由口令派生的 (w0, w1)；握手结束后 [destroy]。 */
class ProverSecrets internal constructor(
    internal val w0: ByteArray,
    internal val w1: ByteArray,
) {
    fun destroy() {
        w0.fill(0)
        w1.fill(0)
    }
}

/**
 * 认证成功后双方共有的秘密，口令认证与信任设备的免密连接（[TrustKeyExchange]）都得到它：[sharedKey] 即 K_shared
 * （派生 Sealed 方向密钥），[transcriptHash] 为转录的 SHA-256（identity-proof 的签名内容，docs/03 §6.3）。用完 [destroy]。
 */
class SharedSecrets internal constructor(
    val sharedKey: ByteArray,
    val transcriptHash: ByteArray,
) {
    fun destroy() {
        sharedKey.fill(0)
        transcriptHash.fill(0)
    }
}

/** 证明方确认成功：把 [confirmP] 发给验证方，自己持有 [result]。 */
class Spake2PlusProverFinish internal constructor(
    val confirmP: ByteArray,
    val result: SharedSecrets,
)

/** 验证方对 shareP 的回应：[shareV] 与 [confirmV] 一起发回证明方。 */
class Spake2PlusReply internal constructor(
    val shareV: ByteArray,
    val confirmV: ByteArray,
)

/**
 * 证明方（主控端）。用 [start] 创建：随机取 x，[shareP] = x·P + w0·M。
 *
 * 不是线程安全的；一次握手用一个实例，结束后调用 [destroy]。
 */
class Spake2PlusProver internal constructor(
    private val crypto: CryptoProvider,
    private val context: ByteArray,
    private val idProver: ByteArray,
    private val idVerifier: ByteArray,
    private val secrets: ProverSecrets,
    private val x: ByteArray,
) {
    /** X，发给验证方的公开份额。 */
    val shareP: ByteArray = crypto.p256Add(crypto.p256MulBase(x), crypto.p256Mul(secrets.w0, Spake2Plus.M))

    /**
     * 处理验证方的 shareV 与 confirmV。shareV 无效或 confirmV 不符（口令错误或被篡改）返回 null。
     */
    fun finish(
        shareV: ByteArray,
        confirmV: ByteArray,
    ): Spake2PlusProverFinish? {
        if (!crypto.p256IsValidPoint(shareV)) return null
        val keys =
            try {
                // Y − w0·N 为无穷远点说明对端构造了恶意份额，引擎会报错。
                val unblinded = crypto.p256Subtract(shareV, crypto.p256Mul(secrets.w0, Spake2Plus.N))
                val z = crypto.p256Mul(x, unblinded)
                val v = crypto.p256Mul(secrets.w1, unblinded)
                val transcript = Spake2Plus.transcript(context, idProver, idVerifier, shareP, shareV, z, v, secrets.w0)
                Spake2Plus.keySchedule(crypto, transcript).also {
                    z.fill(0)
                    v.fill(0)
                    unblinded.fill(0)
                    transcript.fill(0)
                }
            } catch (_: Exception) {
                // 引擎对恶意份额（结果为无穷远点等）报错：按认证失败处理。
                return null
            }
        try {
            val expected = crypto.hmacSha256(keys.confirmV, shareP)
            if (!constantTimeEquals(expected, confirmV)) return null
            val confirmP = crypto.hmacSha256(keys.confirmP, shareV)
            return Spake2PlusProverFinish(confirmP, SharedSecrets(keys.shared.copyOf(), keys.main.copyOf()))
        } finally {
            keys.destroy()
        }
    }

    fun destroy() {
        x.fill(0)
        secrets.destroy()
    }

    companion object {
        /** 开始一次认证；[secrets] 由本实例接管，[destroy] 时一并清零。 */
        fun start(
            crypto: CryptoProvider,
            context: ByteArray,
            idProver: ByteArray,
            idVerifier: ByteArray,
            secrets: ProverSecrets,
        ): Spake2PlusProver = Spake2PlusProver(crypto, context, idProver, idVerifier, secrets, crypto.p256RandomScalar())
    }
}

/**
 * 验证方（被控端）。用 [start] 创建，先 [respond] 再 [finish]。
 *
 * 不是线程安全的；一次握手用一个实例，结束后调用 [destroy]。[verifier] 归调用方所有，这里不清零。
 */
class Spake2PlusVerifier internal constructor(
    private val crypto: CryptoProvider,
    private val context: ByteArray,
    private val idProver: ByteArray,
    private val idVerifier: ByteArray,
    private val verifier: PasswordVerifier,
    private val y: ByteArray,
) {
    private var pending: Spake2Plus.KeySchedule? = null
    private var shareV: ByteArray? = null

    /** 处理证明方的 shareP，返回 (shareV, confirmV)；shareP 无效返回 null。 */
    fun respond(shareP: ByteArray): Spake2PlusReply? {
        check(pending == null) { "respond 只能调用一次" }
        if (!crypto.p256IsValidPoint(shareP)) return null
        return try {
            val w0 = verifier.w0
            val share = crypto.p256Add(crypto.p256MulBase(y), crypto.p256Mul(w0, Spake2Plus.N))
            val unblinded = crypto.p256Subtract(shareP, crypto.p256Mul(w0, Spake2Plus.M))
            val z = crypto.p256Mul(y, unblinded)
            val v = crypto.p256Mul(y, verifier.registrationRecord)
            val transcript = Spake2Plus.transcript(context, idProver, idVerifier, shareP, share, z, v, w0)
            val keys = Spake2Plus.keySchedule(crypto, transcript)
            z.fill(0)
            v.fill(0)
            unblinded.fill(0)
            transcript.fill(0)
            pending = keys
            shareV = share
            Spake2PlusReply(share, crypto.hmacSha256(keys.confirmV, shareP))
        } catch (_: Exception) {
            null
        }
    }

    /** 校验证明方的 confirmP；口令错误或被篡改返回 null。 */
    fun finish(confirmP: ByteArray): SharedSecrets? {
        val keys = checkNotNull(pending) { "先调用 respond" }
        val share = checkNotNull(shareV)
        val expected = crypto.hmacSha256(keys.confirmP, share)
        if (!constantTimeEquals(expected, confirmP)) return null
        return SharedSecrets(keys.shared.copyOf(), keys.main.copyOf())
    }

    fun destroy() {
        y.fill(0)
        pending?.destroy()
        pending = null
    }

    companion object {
        fun start(
            crypto: CryptoProvider,
            context: ByteArray,
            idProver: ByteArray,
            idVerifier: ByteArray,
            verifier: PasswordVerifier,
        ): Spake2PlusVerifier = Spake2PlusVerifier(crypto, context, idProver, idVerifier, verifier, crypto.p256RandomScalar())
    }
}

/**
 * 常量时间比较：逐字节异或累加，不提前返回，避免按耗时逐字节猜出确认值（docs/03 §6.2）。
 * 只是比较，不是密码算法；与 JDK 的 MessageDigest.isEqual 做法相同。
 */
internal fun constantTimeEquals(
    a: ByteArray,
    b: ByteArray,
): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (index in a.indices) diff = diff or (a[index].toInt() xor b[index].toInt())
    return diff == 0
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "十六进制长度必须为偶数" }
    return ByteArray(length / 2) { index -> substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}
