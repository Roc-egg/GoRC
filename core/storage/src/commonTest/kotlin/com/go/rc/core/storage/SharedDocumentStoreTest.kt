package com.go.rc.core.storage

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SharedDocumentStoreTest {
    private class Documents : DocumentStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(
            key: String,
            value: String,
        ) {
            values[key] = value
        }

        override suspend fun delete(key: String) {
            values.remove(key)
        }
    }

    private class Secrets : SecretStore {
        val values = mutableMapOf<String, ByteArray>()

        override suspend fun get(name: String) = values[name]

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            values[name] = value
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    private val names = setOf("settings", "trusted-devices")

    @Test
    fun upgradeKeepsExistingDataAndOnlySharesTheListedDocuments() =
        runTest {
            val files = Documents().apply { values += mapOf("settings" to "旧设置", "recent-connections" to "最近") }
            val secrets = Secrets()
            val app = SharedDocumentStore(files, secrets, names).apply { adopt() }
            val extension = SharedDocumentStore(null, secrets, names)
            assertEquals("旧设置", extension.read("settings"))
            assertNull(extension.read("recent-connections"), "没有列出的文档扩展看不到")
            assertEquals("最近", app.read("recent-connections"))

            // 扩展写入后主应用读到的是新内容；再次启动不会用旧文件盖掉它。
            extension.write("trusted-devices", "扩展里新增的信任")
            app.write("settings", "新设置")
            SharedDocumentStore(files, secrets, names).adopt()
            assertEquals("扩展里新增的信任", app.read("trusted-devices"))
            assertEquals("新设置", extension.read("settings"))
        }

    @Test
    fun reinstallingStartsEmpty() =
        runTest {
            val secrets = Secrets()
            SharedDocumentStore(Documents(), secrets, names).write("trusted-devices", "卸载前的信任")
            val reinstalled = SharedDocumentStore(Documents(), secrets, names).apply { adopt() }
            assertNull(reinstalled.read("trusted-devices"))
        }
}
