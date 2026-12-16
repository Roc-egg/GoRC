package com.go.rc.core.log

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** 收集日志的测试用输出目标。 */
private class RecordingSink : LogSink {
    val records = mutableListOf<LogRecord>()

    override fun write(record: LogRecord) {
        records += record
    }
}

class LogTest {
    @AfterTest
    fun resetGlobalState() {
        // Log 是全局单例，每个测试结束后恢复默认状态，避免测试之间互相影响。
        Log.install()
        Log.minLevel = LogLevel.INFO
    }

    @Test
    fun dropsRecordsBelowMinLevel() {
        val sink = RecordingSink()
        Log.install(sink)
        Log.d("t") { "调试" }
        Log.i("t") { "信息" }
        Log.minLevel = LogLevel.DEBUG
        Log.d("t") { "调试 2" }
        assertEquals(listOf("信息", "调试 2"), sink.records.map { it.message }, "默认级别 INFO 应丢弃 DEBUG，调低后应输出")
    }

    @Test
    fun doesNotEvaluateMessageWhenLevelDisabled() {
        Log.install(RecordingSink())
        var evaluated = false
        Log.d("t") {
            evaluated = true
            "不应拼装"
        }
        assertTrue(!evaluated, "级别未开启时不应求值消息")
    }

    @Test
    fun doesNotEvaluateMessageWhenNoSinkInstalled() {
        var evaluated = false
        Log.e("t") {
            evaluated = true
            "不应拼装"
        }
        assertTrue(!evaluated, "没有输出目标时不应求值消息")
    }

    @Test
    fun deliversRecordToEveryInstalledSinkWithCurrentTime() {
        val first = RecordingSink()
        val second = RecordingSink()
        Log.install(first, second)
        val error = IllegalStateException("坏了")
        val before = nowMillis()
        Log.w("engine", error) { "回调超时" }
        val after = nowMillis()
        listOf(first, second).forEach { sink ->
            val record = sink.records.single()
            assertEquals(LogLevel.WARN, record.level, "级别应原样传递")
            assertEquals("engine", record.tag, "tag 应原样传递")
            assertEquals("回调超时", record.message, "消息应原样传递")
            assertEquals(error, record.throwable, "异常应原样传递")
            assertTrue(record.timestampMillis in before..after, "时间戳应取写日志时的当前时间")
        }
    }

    @Test
    fun sinkFailureDoesNotReachCallerOrOtherSinks() {
        val healthy = RecordingSink()
        Log.install(LogSink { throw IllegalStateException("磁盘已满") }, healthy)
        Log.i("t") { "继续" }
        assertEquals(1, healthy.records.size, "前一个输出目标失败时，后面的仍应收到日志，调用方也不应收到异常")
    }

    @Test
    fun installReplacesAndRemoveSinkStopsDelivery() {
        val old = RecordingSink()
        val new = RecordingSink()
        Log.install(old)
        Log.install(new)
        Log.i("t") { "一" }
        assertTrue(old.records.isEmpty(), "install 应替换原有输出目标")
        val extra = RecordingSink()
        Log.addSink(extra)
        Log.i("t") { "二" }
        Log.removeSink(new)
        Log.i("t") { "三" }
        assertEquals(listOf("一", "二"), new.records.map { it.message }, "移除后不应再收到日志")
        assertEquals(listOf("二", "三"), extra.records.map { it.message }, "追加的输出目标应从追加时开始收到日志")
    }

    @Test
    fun loggerUsesItsTag() {
        val sink = RecordingSink()
        Log.install(sink)
        Logger("signal").e { "连接失败" }
        assertEquals("signal", sink.records.single().tag, "Logger 应使用构造时的 tag")
        assertEquals(LogLevel.ERROR, sink.records.single().level, "Logger.e 应写 ERROR 级别")
    }

    @Test
    fun formatLineUsesUtcTimestampLevelLetterAndThrowableSummary() {
        val record = LogRecord(1_234, LogLevel.INFO, "engine", "已连接", IllegalStateException("坏了"))
        assertEquals("1970-01-01T00:00:01.234Z I engine: 已连接 | IllegalStateException: 坏了", record.formatLine(), "单行格式应固定")
        assertEquals(
            "无异常",
            LogRecord(0, LogLevel.ERROR, "t", "无异常").messageWithThrowable(),
            "没有异常时只输出消息",
        )
        assertEquals(
            "失败 | IllegalArgumentException",
            LogRecord(0, LogLevel.ERROR, "t", "失败", IllegalArgumentException()).messageWithThrowable(),
            "异常没有消息时只输出类型",
        )
    }

    @OptIn(ExperimentalTime::class)
    private fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()
}
