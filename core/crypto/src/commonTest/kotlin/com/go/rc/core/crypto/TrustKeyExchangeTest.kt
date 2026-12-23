package com.go.rc.core.crypto

import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 信任设备的免密密钥交换（docs/03 §6.4）。向量由另写的 Python 实现算出，其中 ECDH 用 NIST CAVS 的 P-256 用例；
 * 原生引擎与 Web 的 @noble 跑同一份，结果一致两端才能互相连接。
 */
class TrustKeyExchangeTest {
    @Test
    fun matchesKnownAnswer() {
        val crypto = cryptoUnderTest() ?: return
        val exchange =
            TrustKeyExchange(
                crypto,
                TrustRole.CONTROLLER,
                SESSION_ID,
                ByteArray(32) { 0x11 },
                ByteArray(32) { 0x22 },
                SCALAR_C.hexToBytes(),
            )
        assertContentEquals(EPHEMERAL_C.hexToBytes(), exchange.ephemeral, "eC")
        val secrets = assertNotNull(exchange.agree(EPHEMERAL_S.hexToBytes()))
        assertContentEquals(TRANSCRIPT_HASH.hexToBytes(), secrets.transcriptHash, "H")
        assertContentEquals(K_SHARED.hexToBytes(), secrets.sharedKey, "K_shared")
    }

    @Test
    fun rejectsInvalidEphemeral() {
        val crypto = cryptoUnderTest() ?: return
        val exchange = TrustKeyExchange.start(crypto, TrustRole.CONTROLLED, SESSION_ID, ByteArray(32), ByteArray(32))
        val offCurve = EPHEMERAL_S.hexToBytes().also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertNull(exchange.agree(offCurve), "不在曲线上的点必须被拒")
        assertNull(exchange.agree(ByteArray(65)))
        assertNull(exchange.agree(ByteArray(0)))
    }

    @Test
    fun signaturesBindRoleIdentityAndTranscript() =
        runTest {
            val crypto = cryptoUnderTest() ?: return@runTest
            val controllerIdentity = platformIdentityKeyStore(MemorySecretStore())
            val controlledIdentity = platformIdentityKeyStore(MemorySecretStore())
            val controllerKey = controllerIdentity.publicKey()
            val controlledKey = controlledIdentity.publicKey()
            val controller = TrustKeyExchange.start(crypto, TrustRole.CONTROLLER, SESSION_ID, controllerKey, controlledKey)
            val controlled = TrustKeyExchange.start(crypto, TrustRole.CONTROLLED, SESSION_ID, controllerKey, controlledKey)
            val atController = assertNotNull(controller.agree(controlled.ephemeral))
            val atControlled = assertNotNull(controlled.agree(controller.ephemeral))
            assertContentEquals(atController.sharedKey, atControlled.sharedKey)
            assertContentEquals(atController.transcriptHash, atControlled.transcriptHash)

            val reply = controlled.sign(controlledIdentity, atControlled)
            assertTrue(controller.verifyPeer(atController, reply))
            assertTrue(controlled.verifyPeer(atControlled, controller.sign(controllerIdentity, atController)))

            // 冒充者只知道公钥、没有私钥：用自己的身份签的名通不过。
            assertFalse(controller.verifyPeer(atController, controlled.sign(controllerIdentity, atControlled)))
            // 自己的签名不能反射回来当作对方的。
            assertFalse(controlled.verifyPeer(atControlled, reply))
            // 换一次连接（新的临时密钥）后，旧签名失效。
            val next = TrustKeyExchange.start(crypto, TrustRole.CONTROLLER, SESSION_ID, controllerKey, controlledKey)
            assertFalse(next.verifyPeer(assertNotNull(next.agree(controlled.ephemeral)), reply))
        }

    private class MemorySecretStore : SecretStore {
        private val values = mutableMapOf<String, ByteArray>()

        override suspend fun get(name: String): ByteArray? = values[name]?.copyOf()

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            values[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    private companion object {
        val SESSION_ID = ByteArray(16) { it.toByte() }

        /** NIST CAVS 14.1 ECC CDH P-256 第 0 组的私钥与对方公钥。 */
        const val SCALAR_C = "7d7dc5f71eb29ddaf80d6214632eeae03d9058af1fb6d22ed80badb62bc1a534"
        const val EPHEMERAL_S =
            "04700c48f77f56584c5cc632ca65640db91b6bacce3a4df6b42ce7cc838833d287db71e509e3fd9b060ddb20ba5c51dcc5948d46fbf640dfe0441782cab85fa4ac"
        const val EPHEMERAL_C =
            "04ead218590119e8876b29146ff89ca61770c4edbbf97d38ce385ed281d8a6b23028af61281fd35e2fa7002523acc85a429cb06ee6648325389f59edfce1405141"
        const val TRANSCRIPT_HASH = "31a8b1f197c4b74cab0dfb1146f16ddff19290f54548fcf2e14b9c2e8a123512"
        const val K_SHARED = "d87b4fc82f1e771efb643713938a30e7cbfd3504e283689245f0cfb40a4bdf0a"
    }
}
