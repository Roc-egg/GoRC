package com.go.rc.core.log

/**
 * 日志脱敏工具（docs/05 §6）。凡是可能带出 IP、SDP、密钥、口令的内容，进日志前都经这里处理。
 *
 * 原则：宁可多遮。解析不了的输入不原样输出，而是返回固定占位符，因为解析失败的内容
 * 恰恰可能是攻击者构造的、夹带了敏感数据的字符串。
 */
object Redact {
    /** 密钥、口令、指纹等一律替换成的占位符。 */
    const val REDACTED: String = "[redacted]"

    /** [ip] 无法解析时的占位符。 */
    const val INVALID_IP: String = "[ip]"

    /** [iceCandidate] 无法解析时的占位符。 */
    const val INVALID_CANDIDATE: String = "[candidate]"

    /** mDNS 候选主机名（`<uuid>.local`）的占位符：主机名虽是随机的，但在同一局域网内可以关联到设备。 */
    const val MDNS_HOST: String = "[mdns]"

    private const val SESSION_ID_PREFIX_LENGTH = 8
    private const val MAX_TOKEN_LENGTH = 32
    private val candidateTypes = setOf("host", "srflx", "prflx", "relay")

    /**
     * IP 地址只保留网段：IPv4 保留前两段（`192.168.1.23` → `192.168.x.x`），IPv6 保留前两组
     * （`2001:db8:85a3::1` → `2001:db8:x:x`）。足以区分局域网、运营商网络与公网，又不能定位到具体设备。
     *
     * 接受带方括号与区域标识（`[fe80::1%en0]`）的写法；区域标识是网卡名，一并去掉。
     * IPv4 映射地址（`::ffff:192.168.1.5`）按 IPv6 处理，只剩 `0:0:x:x`，不会漏出其中的 IPv4。
     */
    fun ip(address: String): String {
        val bare = address.trim().removeSurrounding("[", "]")
        parseIpv4(bare)?.let { return "${it[0]}.${it[1]}.x.x" }
        parseIpv6(bare.substringBefore('%'))?.let { return "${it[0].toString(16)}:${it[1].toString(16)}:x:x" }
        return INVALID_IP
    }

    /**
     * ICE 候选（RFC 8839 `candidate-attribute`，可带 `a=` 前缀）：连接地址与 `raddr` 改为 [ip] 的形式，
     * mDNS 主机名改为 [MDNS_HOST]，其余字段（传输协议、优先级、端口、`typ`、`tcptype`）原样保留，
     * 排查打洞问题时仍能看出候选类型与协议。
     */
    fun iceCandidate(line: String): String {
        val trimmed = line.trim()
        val prefix = if (trimmed.startsWith("a=")) "a=" else ""
        val tokens =
            trimmed
                .removePrefix(prefix)
                .split(' ')
                .filter { it.isNotEmpty() }
                .toMutableList()
        val wellFormed =
            tokens.size >= 8 &&
                tokens[0].startsWith("candidate:") &&
                tokens[6] == "typ"
        if (!wellFormed) return INVALID_CANDIDATE
        tokens[4] = candidateAddress(tokens[4])
        val related = tokens.indexOf("raddr")
        if (related >= 0) {
            if (related + 1 >= tokens.size) return INVALID_CANDIDATE
            tokens[related + 1] = candidateAddress(tokens[related + 1])
        }
        return prefix + tokens.joinToString(" ")
    }

    /**
     * SDP 摘要：只列出媒体类型、编码名与各类候选的数量，例如
     * `media=video,application codecs=H265,H264,rtx candidates=host:2,srflx:1`。
     *
     * 不输出连接地址、DTLS 指纹、`ice-ufrag`/`ice-pwd` 等任何其他字段。SDP 可能来自对端，
     * 编码名只保留字母数字与 `-_.`，其他内容一律记为 `?`，候选类型只认标准的四种，其余记为 `other`。
     */
    fun sdpSummary(sdp: String): String {
        val media = mutableListOf<String>()
        val codecs = mutableListOf<String>()
        val candidates = linkedMapOf<String, Int>()
        for (raw in sdp.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("m=") -> {
                    media += safeToken(line.removePrefix("m=").substringBefore(' '))
                }

                line.startsWith("a=rtpmap:") -> {
                    val codec = safeToken(line.substringAfter(' ', missingDelimiterValue = "").substringBefore('/'))
                    if (codec !in codecs) codecs += codec
                }

                line.startsWith("a=candidate:") -> {
                    val parts = line.split(' ')
                    val typeIndex = parts.indexOf("typ")
                    val type = parts.getOrNull(typeIndex + 1)?.takeIf { typeIndex >= 0 && it in candidateTypes } ?: "other"
                    candidates[type] = (candidates[type] ?: 0) + 1
                }
            }
        }
        val candidateText = candidates.entries.joinToString(",") { "${it.key}:${it.value}" }
        return "media=${media.orNone()} codecs=${codecs.orNone()} candidates=${candidateText.ifEmpty { "none" }}"
    }

    /** 会话 ID 只记录前 8 位：足以在同一份日志里关联同一会话，又不能用来冒充会话。 */
    fun sessionId(id: String): String = id.take(SESSION_ID_PREFIX_LENGTH)

    /**
     * DTLS 证书指纹等协议指纹一律不记录（docs/05 §6）。
     *
     * 注意与“身份指纹”（docs/03 §4.1，公钥 SHA-256 的前 8 字节）区分：身份指纹本来就是为日志设计的，可以直接记录。
     */
    @Suppress("UNUSED_PARAMETER")
    fun fingerprint(value: String?): String = REDACTED

    /**
     * 口令、密钥、Sealed 明文、剪贴板、按键内容等一律不记录。保留参数是为了让调用处读起来明确
     * “这里本来有一个敏感值，被有意遮掉了”，而不是被遗漏。
     */
    @Suppress("UNUSED_PARAMETER")
    fun secret(value: Any?): String = REDACTED

    private fun candidateAddress(address: String): String = if (address.endsWith(".local", ignoreCase = true)) MDNS_HOST else ip(address)

    private fun safeToken(token: String): String =
        if (token.isNotEmpty() &&
            token.length <= MAX_TOKEN_LENGTH &&
            token.all { (it.isLetterOrDigit() && it.code < 128) || it == '-' || it == '_' || it == '.' }
        ) {
            token
        } else {
            "?"
        }

    private fun List<String>.orNone(): String = if (isEmpty()) "none" else joinToString(",")

    /** 解析点分十进制 IPv4；每段 1–3 位十进制且不超过 255。 */
    private fun parseIpv4(text: String): IntArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val value = part.toInt()
            if (value > 255) return null
            octets[index] = value
        }
        return octets
    }

    /**
     * 解析 IPv6 为 8 组 16 位整数（RFC 4291 §2.2）：支持 `::` 压缩与末尾内嵌 IPv4。
     * 不接受区域标识，调用方先去掉。
     */
    private fun parseIpv6(text: String): IntArray? {
        if (text.isEmpty() || !text.contains(':')) return null
        val compressions = text.windowed(2).count { it == "::" }
        if (compressions > 1 || text.contains(":::")) return null
        val head: List<String>
        val tail: List<String>
        if (compressions == 1) {
            head = text.substringBefore("::").split(':').filter { it.isNotEmpty() }
            tail = text.substringAfter("::").split(':').filter { it.isNotEmpty() }
            // 去掉 :: 之后，首尾不应再有单独的冒号（如 ":1::2"）。
            if (text.substringBefore("::").let { it.startsWith(':') || it.endsWith(':') }) return null
            if (text.substringAfter("::").let { it.startsWith(':') || it.endsWith(':') }) return null
        } else {
            head = text.split(':')
            tail = emptyList()
        }
        val groups = mutableListOf<Int>()
        val tailGroups = mutableListOf<Int>()
        if (!parseGroups(head, groups, allowIpv4 = tail.isEmpty() && compressions == 0)) return null
        if (!parseGroups(tail, tailGroups, allowIpv4 = true)) return null
        val explicit = groups.size + tailGroups.size
        if (compressions == 1) {
            // :: 至少代表一组零。
            if (explicit > 7) return null
            repeat(8 - explicit) { groups += 0 }
        } else if (explicit != 8) {
            return null
        }
        groups += tailGroups
        return groups.toIntArray()
    }

    private fun parseGroups(
        parts: List<String>,
        into: MutableList<Int>,
        allowIpv4: Boolean,
    ): Boolean {
        for ((index, part) in parts.withIndex()) {
            if (index == parts.lastIndex && allowIpv4 && part.contains('.')) {
                val ipv4 = parseIpv4(part) ?: return false
                into += (ipv4[0] shl 8) or ipv4[1]
                into += (ipv4[2] shl 8) or ipv4[3]
                continue
            }
            if (part.isEmpty() || part.length > 4) return false
            val value = part.toIntOrNull(16) ?: return false
            // toIntOrNull 接受前导正负号，IPv6 组不允许。
            if (!part.all { it.isHexDigitChar() }) return false
            into += value
        }
        return true
    }

    private fun Char.isHexDigitChar(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
