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

    /** 用户在密码框里填的是不是临时密码；不是就按固定密码（ADR-046）。设置固定密码时不收长得像临时密码的，两种不会混。 */
    fun isTemporary(input: String): Boolean {
        val normalized = normalizeTemporary(input)
        return normalized.length == TEMPORARY_LENGTH && normalized.all { it in TEMPORARY_ALPHABET }
    }

    /** 参与口令认证的字节（docs/03 §6.2），用完由调用方清零。 */
    fun toBytes(input: String): ByteArray = (if (isTemporary(input)) normalizeTemporary(input) else input.trim()).encodeToByteArray()

    /** 检查固定密码是否满足最低要求；返回不满足的原因，满足时返回 null。首尾空白不算在内：多半是粘贴时带上的。 */
    fun validatePermanent(input: String): PermanentPasswordProblem? {
        val password = input.trim()
        return when {
            // 别的字符在手机、浏览器上不一定打得出来，同一个字还可能有几种编码。
            password.any { it !in ' '..'~' } -> PermanentPasswordProblem.UNSUPPORTED_CHARACTER

            password.length < PERMANENT_MIN_LENGTH -> PermanentPasswordProblem.TOO_SHORT

            password.toSet().size < 4 -> PermanentPasswordProblem.TOO_REPETITIVE

            password.none { it.isLetter() } -> PermanentPasswordProblem.NO_LETTERS

            password.lowercase().trim { !it.isLetter() } in COMMON_WORDS -> PermanentPasswordProblem.TOO_COMMON

            isTemporary(password) -> PermanentPasswordProblem.LOOKS_TEMPORARY

            else -> null
        }
    }

    /** 泄露的密码库里最常见的词：前后加上数字、符号仍然是最先被猜的。 */
    private val COMMON_WORDS =
        setOf(
            "a",
            "aa",
            "aaa",
            "abc",
            "abcd",
            "abcde",
            "abcdef",
            "abcdefg",
            "abcdefgh",
            "asd",
            "asdf",
            "asdfgh",
            "asdfghjkl",
            "admin",
            "administrator",
            "changeme",
            "computer",
            "dragon",
            "football",
            "gorc",
            "hello",
            "iloveyou",
            "letmein",
            "login",
            "master",
            "monkey",
            "pass",
            "passw",
            "passwd",
            "password",
            "princess",
            "p@ssw0rd",
            "p@ssword",
            "passw0rd",
            "q",
            "qaz",
            "qazwsx",
            "qq",
            "qwe",
            "qwer",
            "qwert",
            "qwerty",
            "qwertyuiop",
            "root",
            "secret",
            "sunshine",
            "superman",
            "test",
            "user",
            "welcome",
            "windows",
            "woaini",
            "zxc",
            "zxcvbn",
            "zxcvbnm",
        )
}

/** 固定密码不满足要求的原因，界面据此给出提示。 */
enum class PermanentPasswordProblem {
    TOO_SHORT,
    TOO_REPETITIVE,

    /** 只有数字与符号。 */
    NO_LETTERS,

    /** 英文字母、数字与符号以外的字符。 */
    UNSUPPORTED_CHARACTER,

    /** 常见词加数字。 */
    TOO_COMMON,

    /** 会被当成临时密码。 */
    LOOKS_TEMPORARY,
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

/**
 * 所有来源加起来的失败太多时，暂停口令认证（docs/03 §7 全局锁定）：换一个身份公钥就能绕过单来源锁定，固定密码又不会自动更换。
 * [windowSeconds] 内失败 [maxFailures] 次即暂停 [basePauseSeconds]；[calmSeconds] 内再触发就翻倍，上限 [maxPauseSeconds]。
 */
data class GlobalLockoutPolicy(
    val windowSeconds: Int = 600,
    val maxFailures: Int = 20,
    val basePauseSeconds: Int = 600,
    val maxPauseSeconds: Int = 6 * 3600,
    val calmSeconds: Int = 24 * 3600,
) {
    /** 接连第 [times] 次（从 1 开始）触发时暂停的秒数。 */
    fun pauseSeconds(times: Int): Int =
        (basePauseSeconds.toLong() shl (times - 1).coerceIn(0, 30)).coerceAtMost(maxPauseSeconds.toLong()).toInt()
}
