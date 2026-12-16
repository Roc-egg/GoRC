package com.go.rc.core.storage

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FileDocumentStoreTest {
    private val root: File = Files.createTempDirectory("gorc-store").toFile()
    private val directory = File(root, "store")
    private val store = FileDocumentStore(directory.path)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun readMissingReturnsNull() =
        runTest {
            assertNull(store.read("settings"))
        }

    @Test
    fun writeThenReadAndOverwrite() =
        runTest {
            store.write("settings", "{\"a\":1}")
            assertEquals("{\"a\":1}", store.read("settings"))
            store.write("settings", "中文内容")
            assertEquals("中文内容", store.read("settings"))
            assertEquals(listOf("settings.json"), directory.list()!!.sorted(), "写入完成后不应残留临时文件")
        }

    @Test
    fun interruptedWriteLeavesPreviousContent() =
        runTest {
            store.write("settings", "旧内容")
            // 模拟上次写入在改名前被杀：只留下写了一半的临时文件。
            File(directory, "settings.json.tmp").writeText("{\"半截")
            assertEquals("旧内容", store.read("settings"))
            store.write("settings", "新内容")
            assertEquals("新内容", store.read("settings"))
            assertEquals(listOf("settings.json"), directory.list()!!.sorted())
        }

    @Test
    fun deleteRemovesDocumentAndIgnoresMissing() =
        runTest {
            store.write("recent-connections", "[]")
            store.delete("recent-connections")
            assertNull(store.read("recent-connections"))
            store.delete("recent-connections")
        }

    @Test
    fun rejectsKeysThatAreNotPlainFileNames() =
        runTest {
            for (key in listOf("../escape", "a/b", "Settings", "", "x.tmp")) {
                assertFailsWith<IllegalArgumentException>(key) { store.write(key, "x") }
            }
        }
}
