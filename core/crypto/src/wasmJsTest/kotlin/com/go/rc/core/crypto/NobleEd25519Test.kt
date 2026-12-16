package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Web 端 Ed25519（@noble/curves 经 Kotlin/Wasm 互操作）的已知答案测试，在 Node.js 中运行：RFC 8032 §7.1 TEST 2。 */
class NobleEd25519Test {
    @Test
    fun matchesRfc8032Vector() {
        val seed = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb".hex()
        val publicKey = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c".hex()
        val message = "72".hex()
        val expected =
            (
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
            ).hex()
        assertContentEquals(publicKey, nobleEd25519PublicKey(seed), "公钥与 RFC 8032 不符")
        val signature = nobleEd25519Sign(seed, message)
        assertContentEquals(expected, signature, "签名与 RFC 8032 不符")
        assertTrue(nobleEd25519Verify(publicKey, message, signature))
        signature[0] = (signature[0].toInt() xor 1).toByte()
        assertFalse(nobleEd25519Verify(publicKey, message, signature), "篡改的签名不应通过")
    }

    @Test
    fun randomBytesDiffer() {
        assertNotEquals(browserRandomBytes(32).toList(), browserRandomBytes(32).toList())
    }

    private fun String.hex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
