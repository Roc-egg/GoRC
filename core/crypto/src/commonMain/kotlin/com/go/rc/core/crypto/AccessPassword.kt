package com.go.rc.core.crypto

/**
 * 访问密码规则（docs/03-protocol-and-security.md §7）。
 *
 * 密码只参与 SPAKE2+，线路上没有任何可离线爆破的材料，所以强度要求针对的是在线猜测；
 * 被控端另外按失败次数指数退避锁定（[LockoutPolicy]）。
 */
object AccessPassword {
    /**
     * 临时密码字符集：小写字母与数字，去掉易混淆的 0/o、1/l/i。
     * 不区分大小写，手机上输入不用切换大小写。
     */
    const val TEMPORARY_ALPHABET = "23456789abcdefghjkmnpqrstuvwxyz"

    /** 临时密码长度：31^8 ≈ 2^39.6。 */
    const val TEMPORARY_LENGTH = 8

    /** 固定密码最短长度。 */
    const val PERMANENT_MIN_LENGTH = 8

    /**
     * 生成临时密码。用拒绝采样消除取模偏差：随机字节落在字符集长度整数倍之外时丢弃重取。
     *
     * @param randomBytes 密码学安全随机数源，通常是 [CryptoProvider.randomBytes]。
     */
    fun generateTemporary(randomBytes: (Int) -> ByteArray): String {
        val alphabetSize = TEMPORARY_ALPHABET.length
        val limit = 256 - 256 % alphabetSize
        val result = StringBuilder(TEMPORARY_LENGTH)
        while (result.length < TEMPORARY_LENGTH) {
            for (byte in randomBytes(TEMPORARY_LENGTH * 2)) {
                val value = byte.toInt() and 0xFF
                if (value < limit && result.length < TEMPORARY_LENGTH) {
                    result.append(TEMPORARY_ALPHABET[value % alphabetSize])
                }
            }
        }
        return result.toString()
    }

    /** 规范化用户输入的临时密码：去掉空白并转小写，再与生成值比较。 */
    fun normalizeTemporary(input: String): String = input.filterNot { it.isWhitespace() }.lowercase()

    /** 检查固定密码是否满足最低要求；返回不满足的原因，满足时返回 null。 */
    fun validatePermanent(password: String): PermanentPasswordProblem? =
        when {
            password.length < PERMANENT_MIN_LENGTH -> PermanentPasswordProblem.TOO_SHORT
            password.toSet().size < 4 -> PermanentPasswordProblem.TOO_REPETITIVE
            password.all { it.isDigit() } -> PermanentPasswordProblem.DIGITS_ONLY
            else -> null
        }
}

/** 固定密码不满足要求的原因，界面据此给出提示。 */
enum class PermanentPasswordProblem {
    TOO_SHORT,
    TOO_REPETITIVE,
    DIGITS_ONLY,
}

/**
 * 被控端的口令失败锁定策略：同一来源连续失败 [freeAttempts] 次后开始锁定，
 * 每多失败一次锁定时长翻倍，上限 [maxLockSeconds]；认证成功后清零。
 */
data class LockoutPolicy(
    val freeAttempts: Int = 5,
    val baseLockSeconds: Int = 30,
    val maxLockSeconds: Int = 3600,
) {
    /** 第 [failures] 次失败之后需要锁定的秒数；0 表示不锁定。 */
    fun lockSecondsAfter(failures: Int): Int {
        if (failures < freeAttempts) return 0
        val doublings = (failures - freeAttempts).coerceAtMost(30)
        val seconds = baseLockSeconds.toLong() shl doublings
        return seconds.coerceAtMost(maxLockSeconds.toLong()).toInt()
    }
}
