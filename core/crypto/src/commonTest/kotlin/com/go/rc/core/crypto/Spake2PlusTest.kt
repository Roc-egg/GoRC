package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SPAKE2+ 与 Sealed 通道的关键正确性：RFC 9383 附录 C 的 P-256/SHA-256 向量（直接给出 w0、w1，绕过 Argon2id），
 * 以及口令注册后两端的完整往返。原语来自当前平台的 [platformCryptoProvider]；没有原生引擎的环境（Web、Android 主机测试、
 * 未构建引擎的桌面）跳过。
 */
class Spake2PlusTest {
    @Test
    fun proverMatchesRfc9383Vector() {
        val crypto = cryptoUnderTest() ?: return
        val prover =
            Spake2PlusProver(crypto, CONTEXT, ID_PROVER, ID_VERIFIER, ProverSecrets(W0.hexToBytes(), W1.hexToBytes()), X.hexToBytes())
        assertContentEquals(SHARE_P.hexToBytes(), prover.shareP, "shareP")
        val finish = assertNotNull(prover.finish(SHARE_V.hexToBytes(), CONFIRM_V.hexToBytes()), "正确的 confirmV 应当通过")
        assertContentEquals(CONFIRM_P.hexToBytes(), finish.confirmP, "confirmP")
        assertContentEquals(K_SHARED.hexToBytes(), finish.result.sharedKey, "K_shared")
        assertContentEquals(K_MAIN.hexToBytes(), finish.result.transcriptHash, "SHA-256(TT) 即 K_main")

        val tampered = CONFIRM_V.hexToBytes().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(prover.finish(SHARE_V.hexToBytes(), tampered), "篡改的 confirmV 必须被拒")
        assertNull(prover.finish(SHARE_V.hexToBytes().also { it[64] = (it[64].toInt() xor 1).toByte() }, CONFIRM_V.hexToBytes()))
    }

    @Test
    fun verifierMatchesRfc9383Vector() {
        val crypto = cryptoUnderTest() ?: return
        val record = PasswordVerifier(ByteArray(16), Argon2Params.DEFAULT, W0.hexToBytes(), L.hexToBytes())
        val verifier = Spake2PlusVerifier(crypto, CONTEXT, ID_PROVER, ID_VERIFIER, record, Y.hexToBytes())
        val reply = assertNotNull(verifier.respond(SHARE_P.hexToBytes()))
        assertContentEquals(SHARE_V.hexToBytes(), reply.shareV, "shareV")
        assertContentEquals(CONFIRM_V.hexToBytes(), reply.confirmV, "confirmV")
        assertNull(verifier.finish(ByteArray(32)), "错误的 confirmP 必须被拒")
        val result = assertNotNull(verifier.finish(CONFIRM_P.hexToBytes()))
        assertContentEquals(K_SHARED.hexToBytes(), result.sharedKey)
        assertContentEquals(K_MAIN.hexToBytes(), result.transcriptHash)
    }

    @Test
    fun transcriptMatchesRfc9383Encoding() {
        val crypto = cryptoUnderTest() ?: return
        val tt =
            Spake2Plus.transcript(
                CONTEXT,
                ID_PROVER,
                ID_VERIFIER,
                SHARE_P.hexToBytes(),
                SHARE_V.hexToBytes(),
                Z.hexToBytes(),
                V.hexToBytes(),
                W0.hexToBytes(),
            )
        assertEquals(570, tt.size)
        assertContentEquals(K_MAIN.hexToBytes(), crypto.sha256(tt), "TT 的编码与 RFC 不一致")
    }

    @Test
    fun registeredPasswordAuthenticatesAndWrongPasswordFails() {
        val crypto = cryptoUnderTest() ?: return
        val record = Spake2Plus.register(crypto, "k7m2p9qx".encodeToByteArray())
        val context = Spake2Plus.context(crypto.randomBytes(16))

        fun attempt(password: String): Pair<Spake2PlusResult?, Spake2PlusResult?> {
            val secrets = Spake2Plus.deriveProverSecrets(crypto, password.encodeToByteArray(), record.salt, record.params)
            val prover = Spake2PlusProver.start(crypto, context, ID_PROVER, ID_VERIFIER, secrets)
            val verifier = Spake2PlusVerifier.start(crypto, context, ID_PROVER, ID_VERIFIER, record)
            val reply = assertNotNull(verifier.respond(prover.shareP))
            val finish = prover.finish(reply.shareV, reply.confirmV) ?: return null to null
            return finish.result to verifier.finish(finish.confirmP)
        }

        val (proverResult, verifierResult) = attempt("k7m2p9qx")
        assertContentEquals(assertNotNull(proverResult).sharedKey, assertNotNull(verifierResult).sharedKey)
        assertContentEquals(proverResult.transcriptHash, verifierResult.transcriptHash)
        assertNull(attempt("k7m2p9qy").first, "错误口令在主控端校验 confirmV 时就应失败")
    }

    @Test
    fun sealedChannelRoundTripsAndRejectsReplayAndTampering() {
        val crypto = cryptoUnderTest() ?: return
        val sharedKey = crypto.randomBytes(32)
        val sessionId = crypto.randomBytes(16)
        val controller = SealedChannel.forController(crypto, sharedKey, sessionId)
        val controlled = SealedChannel.forControlled(crypto, sharedKey, sessionId)

        val first = controller.seal("hello".encodeToByteArray())
        val second = controller.seal("world".encodeToByteArray())
        assertEquals(0, first.seq)
        assertEquals(1, second.seq)
        assertEquals("hello", controlled.open(first.seq, first.ciphertext).decodeToString())
        assertEquals("world", controlled.open(second.seq, second.ciphertext).decodeToString())
        val replay = assertFailsWith<SealedChannelException> { controlled.open(first.seq, first.ciphertext) }
        assertEquals(SealedChannelException.Reason.REPLAYED, replay.reason)

        val reply = controlled.seal("ok".encodeToByteArray())
        assertEquals(0, reply.seq, "每个方向的 seq 独立从 0 开始")
        assertEquals("ok", controller.open(reply.seq, reply.ciphertext).decodeToString())

        val third = controller.seal("bye".encodeToByteArray())
        val tampered = third.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val error = assertFailsWith<SealedChannelException> { controlled.open(third.seq, tampered) }
        assertEquals(SealedChannelException.Reason.AUTHENTICATION_FAILED, error.reason)
        // 用对方向的密钥（自己发给自己）也不能解开：方向密钥不同。
        val own = controller.seal("loop".encodeToByteArray())
        assertFailsWith<SealedChannelException> { controller.open(own.seq + 10, own.ciphertext) }
    }

    private companion object {
        val CONTEXT = "SPAKE2+-P256-SHA256-HKDF-SHA256-HMAC-SHA256 Test Vectors".encodeToByteArray()
        val ID_PROVER = "client".encodeToByteArray()
        val ID_VERIFIER = "server".encodeToByteArray()
        const val W0 = "bb8e1bbcf3c48f62c08db243652ae55d3e5586053fca77102994f23ad95491b3"
        const val W1 = "7e945f34d78785b8a3ef44d0df5a1a97d6b3b460409a345ca7830387a74b1dba"
        const val L =
            "04eb7c9db3d9a9eb1f8adab81b5794c1f13ae3e225efbe91ea487425854c7fc00f00bfedcbd09b2400142d40a14f2064ef31dfaa903b91d1faea7093d835966efd"
        const val X = "d1232c8e8693d02368976c174e2088851b8365d0d79a9eee709c6a05a2fad539"
        const val SHARE_P =
            "04ef3bd051bf78a2234ec0df197f7828060fe9856503579bb1733009042c15c0c1de127727f418b5966afadfdd95a6e4591d171056b333dab97a79c7193e341727"
        const val Y = "717a72348a182085109c8d3917d6c43d59b224dc6a7fc4f0483232fa6516d8b3"
        const val SHARE_V =
            "04c0f65da0d11927bdf5d560c69e1d7d939a05b0e88291887d679fcadea75810fb5cc1ca7494db39e82ff2f50665255d76173e09986ab46742c798a9a68437b048"
        const val Z =
            "04bbfce7dd7f277819c8da21544afb7964705569bdf12fb92aa388059408d50091a0c5f1d3127f56813b5337f9e4e67e2ca633117a4fbd559946ab474356c41839"
        const val V =
            "0458bf27c6bca011c9ce1930e8984a797a3419797b936629a5a937cf2f11c8b9514b82b993da8a46e664f23db7c01edc87faa530db01c2ee405230b18997f16b68"
        const val K_MAIN = "4c59e1ccf2cfb961aa31bd9434478a1089b56cd11542f53d3576fb6c2a438a29"
        const val CONFIRM_P = "926cc713504b9b4d76c9162ded04b5493e89109f6d89462cd33adc46fda27527"
        const val CONFIRM_V = "9747bcc4f8fe9f63defee53ac9b07876d907d55047e6ff2def2e7529089d3e68"
        const val K_SHARED = "0c5f8ccd1413423a54f6c1fb26ff01534a87f893779c6e68666d772bfd91f3e7"
    }
}

/** 当前平台的原语；没有原生引擎（或 Web 尚未实现）时返回 null，调用方跳过测试。 */
internal fun cryptoUnderTest(): CryptoProvider? =
    try {
        platformCryptoProvider()
    } catch (e: Exception) {
        println("跳过：当前环境没有可用的密码学原语（${e::class.simpleName}）")
        null
    }
