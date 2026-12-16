package com.go.rc.core.signal

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SignalUrlTest {
    private fun valid(text: String): SignalUrl = assertIs<SignalUrlResult.Valid>(SignalUrl.parse(text), "应接受 $text").url

    private fun invalid(text: String): SignalUrlError = assertIs<SignalUrlResult.Invalid>(SignalUrl.parse(text), "应拒绝 $text").error

    @Test
    fun secureUrlsAreAcceptedForAnyHostAndGetSignalPath() {
        val url = valid("wss://Signal.Example.com")
        assertEquals("wss://signal.example.com/v1/signal", url.endpoint)
        assertEquals("signal.example.com", url.host)
        assertTrue(url.secure)
        assertEquals("wss://signal.example.com:8443/v1/signal", valid("wss://signal.example.com:8443/").endpoint)
        assertEquals("wss://example.com/gorc/v1/signal", valid("wss://example.com/gorc").endpoint, "反向代理子路径应保留")
        assertEquals("wss://example.com/v1/signal", valid("wss://example.com/v1/signal").endpoint, "已带信令路径时不重复拼接")
        assertEquals("signal.example.com", valid("  wss://signal.example.com:443  ").host, "签名主机名不带端口")
    }

    @Test
    fun plainWebSocketIsLimitedToLocalAddresses() {
        listOf(
            "ws://127.0.0.1:21880",
            "ws://localhost:21880",
            "ws://10.0.0.5:21880",
            "ws://172.16.0.1",
            "ws://172.31.255.255",
            "ws://192.168.1.20:21880",
            "ws://100.64.0.1",
            "ws://169.254.10.10",
            "ws://nas.local:21880",
            "ws://[::1]:21880",
            "ws://[fe80::1]",
            "ws://[fd12:3456::1]",
        ).forEach { valid(it) }

        listOf(
            "ws://203.0.113.7",
            "ws://8.8.8.8:21880",
            "ws://signal.example.com",
            "ws://172.32.0.1",
            "ws://192.169.0.1",
            "ws://100.128.0.1",
            "ws://[2001:db8::1]",
            "ws://nas",
        ).forEach { assertEquals(SignalUrlError.INSECURE_PUBLIC_HOST, invalid(it), "明文信令不能指向公网：$it") }
    }

    @Test
    fun ipv6HostDropsBracketsForSigning() {
        val url = valid("ws://[FE80::1]:21880")
        assertEquals("fe80::1", url.host, "签名主机名去掉方括号，与服务端从 Host 头取到的一致")
        assertEquals("ws://[fe80::1]:21880/v1/signal", url.endpoint)
    }

    @Test
    fun rejectsUnsupportedSchemesAndMalformedUrls() {
        assertEquals(SignalUrlError.UNSUPPORTED_SCHEME, invalid("https://signal.example.com"))
        assertEquals(SignalUrlError.UNSUPPORTED_SCHEME, invalid("http://192.168.1.2"))
        listOf(
            "signal.example.com",
            "wss://",
            "wss://:443",
            "wss://signal.example.com:0",
            "wss://signal.example.com:70000",
            "wss://signal.example.com:abc",
            "wss://user@signal.example.com",
            "wss://signal.example.com/?token=1",
            "wss://sig nal.example.com",
            "wss://[::1",
        ).forEach { assertEquals(SignalUrlError.MALFORMED, invalid(it), "格式错误：$it") }
    }

    @Test
    fun authMessageLayoutMatchesProtocol() {
        val nonce = ByteArray(NONCE_SIZE) { 1 }
        val key = ByteArray(PUBLIC_KEY_SIZE) { 2 }
        val message = signalAuthMessage("host.example", nonce, key)
        val prefix = "GoRC-signal-auth-v1".encodeToByteArray()
        assertEquals(prefix.size + 1 + "host.example".length + 1 + NONCE_SIZE + PUBLIC_KEY_SIZE, message.size)
        assertEquals(0, message[prefix.size].toInt(), "上下文与主机名之间用 0x00 分隔")
        assertEquals(0, message[prefix.size + 1 + "host.example".length].toInt(), "主机名与 nonce 之间用 0x00 分隔")
    }

    @Test
    fun base64UrlHasNoPaddingAndToleratesIt() {
        val bytes = byteArrayOf(-1, -2, 0)
        assertEquals("__4A", Base64Url.encode(bytes))
        assertEquals("AQ", Base64Url.encode(byteArrayOf(1)), "编码不带填充")
        assertEquals(listOf<Byte>(1), Base64Url.decode("AQ==")?.toList(), "解码容忍填充")
        assertEquals(null, Base64Url.decode("***"))
    }

    @Test
    fun backoffStartsAtOneSecondAndIsCappedAtSixty() {
        val backoff = Backoff(baseMillis = 1_000, maxMillis = 60_000, random = Random(7))
        assertEquals(1_000, backoff.delayFor(1), "第一次重连等待 1 秒")
        for (attempt in 1..40) {
            val delay = backoff.delayFor(attempt)
            assertTrue(delay in 1_000..60_000, "第 $attempt 次退避 $delay ms 超出 1–60 秒")
        }
        val late = (1..20).map { backoff.delayFor(30) }
        assertTrue(late.all { it >= 30_000 }, "到上限后在 30–60 秒间抖动：$late")
        assertTrue(late.toSet().size > 1, "应有随机抖动，避免客户端同时重连")
    }
}
