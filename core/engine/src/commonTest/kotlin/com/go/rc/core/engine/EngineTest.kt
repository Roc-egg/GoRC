package com.go.rc.core.engine

import com.go.rc.core.log.Log
import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.log.LogSink
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 原生引擎的跨平台验收（docs/06 B1 闸门、Spike S1）：在 macOS / Windows 的 jvmTest 与 iOS 模拟器上实际加载引擎。
 * 没有原生引擎的平台（Web、Android 主机测试）以及本机未构建引擎时 [engineUnderTest] 返回 null，测试直接结束。
 */
@OptIn(ExperimentalAtomicApi::class)
class EngineTest {
    @Test
    fun loadsEngineWithExpectedApiVersion() {
        val engine = engineUnderTest() ?: return
        assertEquals(EXPECTED_ENGINE_API_VERSION, engine.apiVersion, "引擎与绑定层的 C API 版本不一致")
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(engine.version), "引擎版本号格式不对：${engine.version}")
    }

    @Test
    fun datachannelLoopbackSucceedsAndLogsAreRedacted() {
        // 引擎日志从引擎线程回调，用原子引用收集。
        val records = AtomicReference(emptyList<LogRecord>())
        val sink =
            LogSink { record ->
                while (true) {
                    val current = records.load()
                    if (records.compareAndSet(current, current + record)) break
                }
            }
        val previousLevel = Log.minLevel
        Log.minLevel = LogLevel.DEBUG
        Log.addSink(sink)
        try {
            val engine = engineUnderTest() ?: return
            val elapsed = engine.datachannelLoopback(timeoutMillis = 15_000)
            assertTrue(elapsed >= 0, "回环耗时应为非负数：$elapsed")
            val snapshot = records.load()
            assertTrue(
                snapshot.any { it.tag == "engine/diag" && it.message.contains("成功") },
                "引擎日志没有经 core:log 转出：$snapshot",
            )
            val fullAddress = Regex("""(?<![\w.])\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}(?![\w.])""")
            val leaked = snapshot.filter { fullAddress.containsMatchIn(it.message) }
            assertTrue(leaked.isEmpty(), "日志里出现了未打码的 IP 地址：$leaked")
        } finally {
            Log.removeSink(sink)
            Log.minLevel = previousLevel
        }
    }
}

/** 当前平台可测试的引擎；没有原生引擎或本机未构建时返回 null。 */
expect fun engineUnderTest(): NativeEngine?
