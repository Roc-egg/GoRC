package com.go.rc.core.signal

import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.protocol.PublicMailbox
import com.go.rc.core.protocol.PublicMessage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 推算规则是协议的一部分：改了就再也找不到用旧版本的设备（docs/03 §5.4）。 */
class PublicAddressingTest {
    /** 对照值由 Python（SHA-256、HKDF）与 openssl kdf（Argon2id）另外算出。 */
    @Test
    fun matchesValuesComputedByOtherTools() =
        cryptoTest { crypto ->
            val addressing = PublicAddressing(crypto)
            val deviceId = addressing.deviceIdOf(ByteArray(32) { it.toByte() })
            assertEquals("305399209140", deviceId.value)
            val mailbox = addressing.mailboxOf(deviceId)
            assertEquals("JsMZgmcoBVYH0EM7S9qYgQ", mailbox.topic)
            assertEquals("59iZUZmX6U6TJCuwfVJ7lF_o-B_wnpp7FhFou9AqTKw", Base64Url.encode(mailbox.key))
        }

    @Test
    fun opensOnlyIntactLettersInTheRightMailbox() =
        cryptoTest { crypto ->
            val addressing = PublicAddressing(crypto)
            val identity = platformIdentityKeyStore(MemorySecrets())
            val publicKey = identity.publicKey()
            val box = addressing.randomMailbox()
            val message = PublicMessage.Found("r1")
            val letter = addressing.seal(box, identity, publicKey, message)

            val opened = assertNotNull(addressing.open(box, letter))
            assertEquals(message, opened.message)
            assertEquals(addressing.deviceIdOf(publicKey), opened.sender, "来源由签名的公钥算出")
            assertContentEquals(publicKey, opened.publicKey)

            for (index in listOf(0, 5, letter.size / 2, letter.lastIndex)) {
                val tampered = letter.copyOf().also { it[index] = (it[index] + 1).toByte() }
                assertNull(addressing.open(box, tampered), "改动第 $index 个字节")
            }
            assertNull(addressing.open(addressing.randomMailbox(), letter), "别的信箱解不开")
            assertNull(addressing.open(Mailbox(addressing.randomMailbox().topic, box.key), letter), "同一把密钥换个主题也不行")
            assertNull(addressing.open(box, ByteArray(0)))
            assertNull(addressing.open(box, letter.copyOf(20)))
        }

    /** 知道设备码的人有信箱的密钥，但冒充不了别的设备：签名对不上就丢掉。 */
    @Test
    fun rejectsLettersSignedBySomeoneElse() =
        cryptoTest { crypto ->
            val addressing = PublicAddressing(crypto)
            val victim = platformIdentityKeyStore(MemorySecrets()).publicKey()
            val attacker = platformIdentityKeyStore(MemorySecrets())
            val box = addressing.randomMailbox()
            assertNull(addressing.open(box, addressing.seal(box, attacker, victim, PublicMessage.Found("r1"))))
        }

    @Test
    fun acceptsOnlyWellFormedReplyMailboxes() =
        cryptoTest { crypto ->
            val good = PublicAddressing(crypto).randomMailbox().toMessage()
            assertNotNull(Mailbox.of(good))
            assertNull(Mailbox.of(good.copy(topic = "home/temperature")), "不能被指使往别人的主题发消息")
            assertNull(Mailbox.of(good.copy(topic = "#")))
            assertNull(Mailbox.of(good.copy(key = "AAAA")))
            assertNull(Mailbox.of(PublicMailbox("", "")))
        }

    @Test
    fun catalogIdsAreUniqueAndUseEncryptedConnections() {
        assertEquals(
            PublicServers.meeting.size,
            PublicServers.meeting
                .map { it.id }
                .toSet()
                .size,
        )
        assertEquals(
            PublicServers.stun.size,
            PublicServers.stun
                .map { it.id }
                .toSet()
                .size,
        )
        assertTrue(
            PublicServers.meeting.all { server ->
                server.endpoints.isNotEmpty() && server.endpoints.all { it.startsWith("wss://") }
            },
        )
        assertTrue(
            PublicServers.suggestedStun.isNotEmpty() &&
                PublicServers.stun(PublicServers.suggestedStun).size == PublicServers.suggestedStun.size,
        )
        assertFalse(PublicServers.meeting(setOf("emqx", "以后去掉了的")).isEmpty())
        assertEquals(1, PublicServers.meeting(setOf("emqx", "以后去掉了的")).size)
    }
}
