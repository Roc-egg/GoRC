package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Web 端握手原语（@noble 经 Kotlin/Wasm 互操作）的已知答案测试，在 Node.js 中运行。向量与原生引擎的
 * EngineHandshakeCryptoTest 相同，两端算出同样的结果才能互相握手。
 */
class NobleCryptoProviderTest {
    private val crypto: CryptoProvider = NobleCryptoProvider

    @Test
    fun hmacAndHkdfMatchRfcVectors() {
        assertContentEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7".hex(),
            crypto.hmacSha256(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray()),
            "RFC 4231 TC1",
        )
        assertContentEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865".hex(),
            crypto.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(13) { it.toByte() }, ByteArray(10) { (0xf0 + it).toByte() }, 42),
            "RFC 5869 A.1",
        )
    }

    @Test
    fun aesGcmSealsOpensAndRejectsTampering() {
        val key = "feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308".hex()
        val nonce = "cafebabefacedbaddecaf888".hex()
        val aad = "feedfacedeadbeeffeedfacedeadbeefabaddad2".hex()
        val plaintext =
            (
                "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72" +
                    "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39"
            ).hex()
        val sealed = crypto.aesGcmSeal(key, nonce, plaintext, aad)
        assertContentEquals(
            (
                "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa8cb08e48590dbb3da7b08b1056828838" +
                    "c5f61e6393ba7a0abcc9f66276fc6ece0f4e1768cddf8853bb2d551b"
            ).hex(),
            sealed,
            "GCM 测试用例 16",
        )
        assertContentEquals(plaintext, crypto.aesGcmOpen(key, nonce, sealed, aad))
        val tampered = sealed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(crypto.aesGcmOpen(key, nonce, tampered, aad), "篡改的密文必须认证失败")
        assertContentEquals(ByteArray(0), crypto.aesGcmOpen(key, nonce, crypto.aesGcmSeal(key, nonce, ByteArray(0), aad), aad))
    }

    @Test
    fun argon2idMatchesKnownAnswer() {
        assertContentEquals(
            "03aab965c12001c9d7d0d2de33192c0494b684bb148196d73c1df1acaf6d0c2e".hex(),
            crypto.argon2id(ByteArray(32) { 0x01 }, ByteArray(16) { 0x02 }, memoryKiB = 32, iterations = 3, parallelism = 4, length = 32),
        )
    }

    @Test
    fun p256OperationsMatchRfc9383() {
        val w0 = "bb8e1bbcf3c48f62c08db243652ae55d3e5586053fca77102994f23ad95491b3".hex()
        val w1 = "7e945f34d78785b8a3ef44d0df5a1a97d6b3b460409a345ca7830387a74b1dba".hex()
        val x = "d1232c8e8693d02368976c174e2088851b8365d0d79a9eee709c6a05a2fad539".hex()
        val m =
            (
                "04886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f" +
                    "5ff355163e43ce224e0b0e65ff02ac8e5c7be09419c785e0ca547d55a12e2d20"
            ).hex()
        assertContentEquals(
            (
                "04eb7c9db3d9a9eb1f8adab81b5794c1f13ae3e225efbe91ea487425854c7fc00f" +
                    "00bfedcbd09b2400142d40a14f2064ef31dfaa903b91d1faea7093d835966efd"
            ).hex(),
            crypto.p256MulBase(w1),
            "L = w1·P",
        )
        val shareP = crypto.p256Add(crypto.p256MulBase(x), crypto.p256Mul(w0, m))
        assertContentEquals(
            (
                "04ef3bd051bf78a2234ec0df197f7828060fe9856503579bb1733009042c15c0c1" +
                    "de127727f418b5966afadfdd95a6e4591d171056b333dab97a79c7193e341727"
            ).hex(),
            shareP,
            "shareP = x·P + w0·M",
        )
        assertContentEquals(crypto.p256MulBase(x), crypto.p256Subtract(shareP, crypto.p256Mul(w0, m)), "X − w0·M = x·P")
        assertTrue(crypto.p256IsValidPoint(shareP))
        assertFalse(crypto.p256IsValidPoint(shareP.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }))
        val reduced = crypto.p256ScalarReduce(ByteArray(40) { 0xff.toByte() })
        assertTrue(reduced.size == 32 && crypto.p256IsValidPoint(crypto.p256MulBase(reduced)))
        assertTrue(crypto.p256IsValidPoint(crypto.p256MulBase(crypto.p256RandomScalar())))
    }

    @Test
    fun invalidInputsFailWithoutLeakingThem() {
        val zero = ByteArray(32)
        assertFailsWith<IllegalArgumentException> { crypto.p256MulBase(zero) }
        val notOnCurve = ByteArray(65).also { it[0] = 0x04 }
        assertFalse(crypto.p256IsValidPoint(notOnCurve))
        assertFailsWith<IllegalArgumentException> { crypto.p256Mul(crypto.p256RandomScalar(), notOnCurve) }
        val point = crypto.p256MulBase(crypto.p256RandomScalar())
        assertFailsWith<IllegalArgumentException> { crypto.p256Subtract(point, point) }
        assertFalse(crypto.ed25519Verify(ByteArray(31), ByteArray(0), ByteArray(64)))
    }

    private companion object {
        fun String.hex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
