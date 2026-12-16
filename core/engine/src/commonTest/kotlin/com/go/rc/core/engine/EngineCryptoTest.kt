package com.go.rc.core.engine

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 引擎密码学原语经绑定层（JNI / cinterop）的已知答案测试：RFC 8032 §7.1 与 SHA-256("abc")。 */
class EngineCryptoTest {
    @Test
    fun ed25519MatchesRfc8032Vectors() {
        val engine = engineUnderTest() ?: return
        for (vector in VECTORS) {
            val seed = vector.seed.hex()
            val message = vector.message.hex()
            assertContentEquals(vector.publicKey.hex(), engine.ed25519PublicKey(seed), "公钥与 RFC 8032 不符：${vector.name}")
            val signature = engine.ed25519Sign(seed, message)
            assertContentEquals(vector.signature.hex(), signature, "签名与 RFC 8032 不符：${vector.name}")
            assertTrue(engine.ed25519Verify(vector.publicKey.hex(), message, signature), "正确的签名应当验证通过：${vector.name}")
            val tampered = signature.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            assertFalse(engine.ed25519Verify(vector.publicKey.hex(), message, tampered), "篡改的签名不应通过：${vector.name}")
        }
    }

    @Test
    fun generatedKeyPairSignsAndVerifies() {
        val engine = engineUnderTest() ?: return
        val pair = engine.ed25519Generate()
        assertEquals(ED25519_SEED_LENGTH, pair.seed.size)
        assertContentEquals(pair.publicKey, engine.ed25519PublicKey(pair.seed), "生成的公钥应能由种子重新算出")
        val message = "GoRC-signal-auth-v1".encodeToByteArray()
        assertTrue(engine.ed25519Verify(pair.publicKey, message, engine.ed25519Sign(pair.seed, message)))
        assertNotEquals(pair.seed.toList(), engine.ed25519Generate().seed.toList(), "两次生成的种子不应相同")
    }

    @Test
    fun sha256AndRandomWork() {
        val engine = engineUnderTest() ?: return
        assertContentEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".hex(),
            engine.sha256("abc".encodeToByteArray()),
            "SHA-256(\"abc\") 与 FIPS 180-2 不符",
        )
        assertEquals(32, engine.sha256(ByteArray(0)).size)
        assertNotEquals(engine.randomBytes(32).toList(), engine.randomBytes(32).toList(), "两次随机数不应相同")
        assertEquals(0, engine.randomBytes(0).size)
    }

    private class Vector(
        val name: String,
        val seed: String,
        val publicKey: String,
        val message: String,
        val signature: String,
    )

    private companion object {
        val VECTORS =
            listOf(
                Vector(
                    "TEST 1",
                    "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                    "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                    "",
                    "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
                ),
                Vector(
                    "TEST 2",
                    "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                    "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                    "72",
                    "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
                ),
            )

        fun String.hex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
