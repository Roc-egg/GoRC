package com.go.rc.core.storage

import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RollingFileLogSinkTest {
    private val directory: File = Files.createTempDirectory("gorc-logs").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun record(
        index: Int,
        level: LogLevel = LogLevel.INFO,
    ) = LogRecord(1_765_872_509_715L + index, level, "test", "第 $index 条")

    @Test
    fun formatsOneLinePerRecord() {
        val line =
            RollingFileLogSink.format(
                LogRecord(1_765_872_509_715L, LogLevel.WARN, "engine", "多行\n消息", IllegalStateException("坏了")),
            )
        assertEquals("2025-12-16T08:08:29.715Z W/engine: 多行 消息 (IllegalStateException: 坏了)\n", line)
    }

    @Test
    fun rotatesAndKeepsAtMostMaxFiles() =
        runBlocking {
            val sink = RollingFileLogSink(directory.path, maxFiles = 3, maxFileBytes = 200)
            repeat(100) { sink.write(record(it)) }
            sink.flush()
            val names = directory.list()!!.sorted()
            assertEquals(listOf("gorc.1.log", "gorc.2.log", "gorc.log"), names)
            names.forEach { assertTrue(File(directory, it).length() <= 200, "$it 超过单个文件上限") }
            // 最新的记录在 gorc.log 末尾，较旧的在编号更大的文件里。
            assertTrue(File(directory, "gorc.log").readText().trimEnd().endsWith("第 99 条"))
            val oldestKept = File(directory, "gorc.2.log").readLines().first()
            val newestInOldFile = File(directory, "gorc.1.log").readLines().last()
            assertTrue(index(oldestKept) < index(newestInOldFile))
            sink.close()
        }

    @Test
    fun appendsToExistingFileAcrossInstances() =
        runBlocking {
            val first = RollingFileLogSink(directory.path)
            first.write(record(1))
            first.flush()
            first.close()
            val second = RollingFileLogSink(directory.path)
            second.write(record(2))
            second.flush()
            second.close()
            assertEquals(2, File(directory, "gorc.log").readLines().size)
        }

    @Test
    fun unwritableDirectoryDoesNotThrow() =
        runBlocking {
            val blocker = File(directory, "blocked").apply { writeText("这是文件，不是目录") }
            val sink = RollingFileLogSink(File(blocker, "logs").path)
            sink.write(record(1))
            sink.flush()
            sink.close()
        }

    private fun index(line: String): Int = Regex("第 (\\d+) 条").find(line)!!.groupValues[1].toInt()
}
