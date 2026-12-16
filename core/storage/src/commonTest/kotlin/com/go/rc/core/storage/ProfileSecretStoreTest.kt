package com.go.rc.core.storage

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProfileSecretStoreTest {
    private class MemorySecretStore : SecretStore {
        val entries = mutableMapOf<String, ByteArray>()

        override suspend fun get(name: String): ByteArray? = entries[name]?.copyOf()

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            entries[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            entries.remove(name)
        }
    }

    @Test
    fun profilesDoNotSeeEachOthersEntries() =
        runTest {
            val backing = MemorySecretStore()
            val a = ProfileSecretStore(backing, "a")
            val b = ProfileSecretStore(backing, "b")

            a.put("identity.ed25519", byteArrayOf(1))
            assertNull(b.get("identity.ed25519"))
            assertNull(backing.get("identity.ed25519"))
            assertEquals(setOf("a.identity.ed25519"), backing.entries.keys)

            b.put("identity.ed25519", byteArrayOf(2))
            assertContentEquals(byteArrayOf(1), a.get("identity.ed25519"))
            b.delete("identity.ed25519")
            assertContentEquals(byteArrayOf(1), a.get("identity.ed25519"))
        }

    @Test
    fun rejectsInvalidProfileNames() {
        val backing = MemorySecretStore()
        for (name in listOf("", "B", "a.b", "a/b", "x".repeat(17))) {
            assertFailsWith<IllegalArgumentException> { ProfileSecretStore(backing, name) }
        }
    }
}
