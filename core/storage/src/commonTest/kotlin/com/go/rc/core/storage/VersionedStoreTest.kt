package com.go.rc.core.storage

import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VersionedStoreTest {
    @Serializable
    private data class Profile(
        val name: String = "",
        val fps: Int = 60,
    )

    private val memory = InMemoryDocumentStore()
    private val documents = memory.documents
    private val logs = mutableListOf<LogRecord>()

    private fun store(
        version: Int = 1,
        migrations: Map<Int, DocumentMigration> = emptyMap(),
    ) = VersionedStore(memory, "profile", Profile.serializer(), version, { Profile() }, migrations, logSink = { logs += it })

    @Test
    fun missingDocumentLoadsDefault() =
        runTest {
            assertEquals(Profile(), store().load())
            assertTrue(logs.isEmpty(), "文档不存在属于正常情况，不应告警")
        }

    @Test
    fun saveWritesVersionEnvelopeAndLoadsBack() =
        runTest {
            store().save(Profile("办公室", 120))
            val root = StorageJson.parseToJsonElement(documents.getValue("profile")).jsonObject
            assertEquals(1, root.getValue("version").jsonPrimitive.int)
            assertEquals(
                "办公室",
                root
                    .getValue("data")
                    .jsonObject
                    .getValue("name")
                    .jsonPrimitive.content,
            )
            assertEquals(Profile("办公室", 120), store().load())
        }

    @Test
    fun olderVersionIsMigratedStepByStep() =
        runTest {
            // 版本 1 的字段叫 title，版本 2 改名为 name；版本 3 新增 fps，缺省值由类定义提供。
            documents["profile"] = """{"version":1,"data":{"title":"客厅"}}"""
            val migrations =
                mapOf<Int, DocumentMigration>(
                    1 to { data ->
                        val old = data.jsonObject
                        JsonObject(mapOf("name" to old.getValue("title")))
                    },
                    2 to { data -> data },
                )
            assertEquals(Profile("客厅", 60), store(version = 3, migrations = migrations).load())
        }

    @Test
    fun newerVersionIsNotOverwritten() =
        runTest {
            val newer = """{"version":9,"data":{"name":"新版本写的","extra":true}}"""
            documents["profile"] = newer
            val store = store()
            assertEquals(Profile(), store.load())
            assertTrue(store.isReadOnly)
            store.save(Profile("旧版本的修改"))
            assertEquals(newer, documents["profile"], "旧版本不得覆盖新版本写下的数据")
            assertTrue(logs.any { it.level == LogLevel.WARN })
        }

    @Test
    fun corruptDocumentFallsBackToDefaultAndKeepsBackup() =
        runTest {
            documents["profile"] = "{not json"
            val store = store()
            assertEquals(Profile(), store.load())
            assertFalse(store.isReadOnly)
            assertEquals("{not json", documents["profile-corrupt"])
            store.save(Profile("修复后"))
            assertEquals(Profile("修复后"), store.load())
        }

    @Test
    fun missingMigrationIsTreatedAsCorrupt() =
        runTest {
            documents["profile"] = """{"version":1,"data":{"name":"x"}}"""
            assertEquals(Profile(), store(version = 2).load())
            assertTrue(documents.containsKey("profile-corrupt"))
        }

    @Test
    fun wrongDataShapeIsTreatedAsCorrupt() =
        runTest {
            documents["profile"] = """{"version":1,"data":{"fps":"很快"}}"""
            assertEquals(Profile(), store().load())
            assertEquals(
                JsonPrimitive("很快"),
                StorageJson.parseToJsonElement(documents.getValue("profile-corrupt")).jsonObject["data"]!!.jsonObject["fps"],
            )
        }
}
