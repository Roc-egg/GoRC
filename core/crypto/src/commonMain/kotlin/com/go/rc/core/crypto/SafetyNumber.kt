package com.go.rc.core.crypto

/**
 * 安全码：把双方身份公钥的摘要显示成 6 组 4 位数字，供用户在两台设备上当面或电话核对（docs/03 §6.5）。
 *
 * 每组取摘要中连续 5 字节（40 位）按大端解释后对 10^4 取模；40 位远大于 10^4，取模偏差可忽略。
 * 6 组共约 80 位，足以抵御中间人为匹配安全码而做的离线搜索。
 */
object SafetyNumber {
    private const val GROUPS = 6
    private const val BYTES_PER_GROUP = 5
    private const val GROUP_MODULUS = 10_000L

    /** 需要的最少摘要字节数。 */
    const val MIN_DIGEST_SIZE = GROUPS * BYTES_PER_GROUP

    /**
     * 计算用于摘要的输入：两个公钥按字节序排序后拼接，保证两端算出相同结果。
     */
    fun transcript(
        publicKeyA: ByteArray,
        publicKeyB: ByteArray,
    ): ByteArray {
        val (first, second) = if (compare(publicKeyA, publicKeyB) <= 0) publicKeyA to publicKeyB else publicKeyB to publicKeyA
        return "GoRC-safety-number-v1".encodeToByteArray() + first + second
    }

    /** 把 [transcript] 的 SHA-256 摘要格式化为 `1234 5678 9012 3456 7890 1234`。 */
    fun format(digest: ByteArray): String {
        require(digest.size >= MIN_DIGEST_SIZE) { "摘要至少需要 $MIN_DIGEST_SIZE 字节" }
        return (0 until GROUPS).joinToString(" ") { group ->
            var value = 0L
            for (index in 0 until BYTES_PER_GROUP) {
                value = (value shl 8) or (digest[group * BYTES_PER_GROUP + index].toLong() and 0xFF)
            }
            (value % GROUP_MODULUS).toString().padStart(4, '0')
        }
    }

    private fun compare(
        a: ByteArray,
        b: ByteArray,
    ): Int {
        for (index in 0 until minOf(a.size, b.size)) {
            val diff = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}
