package com.go.rc.core.log

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RedactTest {
    @Test
    fun ipv4KeepsFirstTwoOctets() {
        assertEquals("192.168.x.x", Redact.ip("192.168.1.23"), "IPv4 应只保留前两段")
        assertEquals("10.0.x.x", Redact.ip(" 10.0.0.1 "), "首尾空白应被忽略")
    }

    @Test
    fun ipv4RejectsOutOfRangeOrMalformedOctets() {
        listOf("192.168.1.256", "1.2.3", "1.2.3.4.5", "1..2.3", "+1.2.3.4", "a.b.c.d", "1234.1.1.1").forEach {
            assertEquals(Redact.INVALID_IP, Redact.ip(it), "非法 IPv4「$it」应返回占位符")
        }
    }

    @Test
    fun ipv6KeepsFirstTwoGroups() {
        assertEquals("2001:db8:x:x", Redact.ip("2001:db8:85a3::8a2e:370:7334"), "IPv6 应只保留前两组")
        assertEquals("2001:db8:x:x", Redact.ip("2001:0DB8:0:0:0:0:0:1"), "前导零与大小写应规范化")
    }

    @Test
    fun ipv6AcceptsBracketsCompressionAndZoneId() {
        assertEquals("0:0:x:x", Redact.ip("[::1]"), "方括号与开头的 :: 应能解析")
        assertEquals("fe80:0:x:x", Redact.ip("fe80::1%en0"), "区域标识（网卡名）应被去掉")
        assertEquals("0:0:x:x", Redact.ip("::"), "全零地址应能解析")
    }

    @Test
    fun ipv4MappedIpv6DoesNotLeakIpv4() {
        val redacted = Redact.ip("::ffff:192.168.1.5")
        assertEquals("0:0:x:x", redacted, "IPv4 映射地址按 IPv6 处理")
        assertFalse("192" in redacted, "脱敏结果不应包含内嵌的 IPv4")
    }

    @Test
    fun ipv6RejectsMalformedAddresses() {
        listOf("", "abc", "1:2:3:4:5:6:7:8:9", "1::2::3", "12345::", ":1::2", "1:::2", "1:2:3:4:5:6:7", "g::1", "1::+2")
            .forEach { assertEquals(Redact.INVALID_IP, Redact.ip(it), "非法地址「$it」应返回占位符") }
    }

    @Test
    fun iceCandidateRedactsConnectionAndRelatedAddresses() {
        val line = "a=candidate:842163049 1 udp 1677729535 203.0.113.7 46154 typ srflx raddr 192.168.1.23 rport 46154 generation 0"
        val redacted = Redact.iceCandidate(line)
        assertEquals(
            "a=candidate:842163049 1 udp 1677729535 203.0.x.x 46154 typ srflx raddr 192.168.x.x rport 46154 generation 0",
            redacted,
            "应只替换连接地址与 raddr，保留协议、端口与类型",
        )
        assertFalse("203.0.113.7" in redacted || "192.168.1.23" in redacted, "脱敏结果不应包含完整 IP")
    }

    @Test
    fun iceCandidateHidesMdnsHostname() {
        val redacted = Redact.iceCandidate("candidate:1 1 UDP 2122317823 3f0c5b8e-7d41-4a8e-9c1e-1b2f3a4c5d6e.local 54321 typ host")
        assertEquals("candidate:1 1 UDP 2122317823 [mdns] 54321 typ host", redacted, "mDNS 主机名应替换为占位符")
    }

    @Test
    fun iceCandidateKeepsTcpTypeAndIpv6Prefix() {
        assertEquals(
            "candidate:2 1 TCP 1518280447 2001:db8:x:x 9 typ host tcptype active",
            Redact.iceCandidate("candidate:2 1 TCP 1518280447 2001:db8::5 9 typ host tcptype active"),
            "TCP 候选应保留 tcptype，IPv6 地址按前两组脱敏",
        )
    }

    @Test
    fun iceCandidateReturnsPlaceholderForUnparseableLine() {
        listOf(
            "garbage 10.0.0.1",
            "candidate:1 1 udp 1 10.0.0.1 9 host",
            "candidate:1 1 udp 1 10.0.0.1 9 typ srflx raddr",
            "",
        ).forEach {
            assertEquals(Redact.INVALID_CANDIDATE, Redact.iceCandidate(it), "无法解析的候选「$it」应整体替换为占位符")
        }
    }

    @Test
    fun sdpSummaryListsMediaCodecsAndCandidateTypesOnly() {
        val sdp =
            """
            v=0
            o=- 4611731400430051336 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            a=group:BUNDLE 0 1
            m=video 9 UDP/TLS/RTP/SAVPF 96 97 98
            c=IN IP4 203.0.113.7
            a=ice-ufrag:F7gI
            a=ice-pwd:x9cml/YzichV2+XlhiMu8g
            a=fingerprint:sha-256 D2:FA:0E:C3:22:59:5E:14:95:69:92:3D:13:B4:84:24:2C:C2:A2:C0:3E:FD:34:8E:5E:EA:6F:AF:52:CE:E6:0F
            a=setup:actpass
            a=rtpmap:96 H265/90000
            a=rtpmap:97 H264/90000
            a=rtpmap:98 rtx/90000
            a=candidate:1 1 udp 2122260223 192.168.1.23 54321 typ host
            a=candidate:2 1 udp 1686052607 203.0.113.7 54321 typ srflx raddr 192.168.1.23 rport 54321
            m=application 9 UDP/DTLS/SCTP webrtc-datachannel
            a=candidate:3 1 udp 2122260223 10.0.0.5 54322 typ host
            """.trimIndent()
        val summary = Redact.sdpSummary(sdp)
        assertEquals("media=video,application codecs=H265,H264,rtx candidates=host:2,srflx:1", summary, "摘要格式应固定")
        listOf("192.168", "203.0", "10.0", "F7gI", "x9cml", "D2:FA", "127.0.0.1").forEach {
            assertFalse(it in summary, "SDP 摘要不应包含「$it」")
        }
    }

    @Test
    fun sdpSummarySanitizesUntrustedTokens() {
        val sdp =
            """
            m=video<192.168.1.1> 9 RTP/SAVPF 96
            a=rtpmap:96 evil<192.168.1.1>/90000
            a=rtpmap:97 一二三/90000
            a=candidate:1 1 udp 1 10.0.0.1 9 typ bogus
            a=candidate:2 1 udp 1 10.0.0.1 9
            """.trimIndent()
        assertEquals(
            "media=? codecs=? candidates=other:2",
            Redact.sdpSummary(sdp),
            "对端可控的字段只保留安全字符，未知候选类型记为 other",
        )
    }

    @Test
    fun sdpSummaryOfEmptySdpSaysNone() {
        assertEquals("media=none codecs=none candidates=none", Redact.sdpSummary(""), "空 SDP 的摘要应为 none")
    }

    @Test
    fun sessionIdKeepsFirstEightCharacters() {
        assertEquals("3f9a0c1b", Redact.sessionId("3f9a0c1b7d2e4f60a1b2c3d4e5f60718"), "会话 ID 只保留前 8 位")
        assertEquals("abc", Redact.sessionId("abc"), "不足 8 位时原样返回")
    }

    @Test
    fun secretsAndFingerprintsAreAlwaysRedacted() {
        assertEquals(Redact.REDACTED, Redact.secret("k7pm3x9q"), "口令应被遮蔽")
        assertEquals(Redact.REDACTED, Redact.secret(null), "空值同样返回占位符，避免泄露“是否设置过”")
        assertEquals(Redact.REDACTED, Redact.fingerprint("sha-256 D2:FA:0E"), "DTLS 指纹应被遮蔽")
    }
}
