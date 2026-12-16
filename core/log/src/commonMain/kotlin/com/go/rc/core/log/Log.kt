package com.go.rc.core.log

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * 全局日志门面（docs/05 §6）。
 *
 * - 默认不安装任何输出目标：应用装配（shared）在启动时调用 [install]，例如控制台 [ConsoleLogSink] 加
 *   core:storage 的滚动日志文件。库代码只管调用 `Log.i(...)`，不关心日志去了哪里。
 * - 消息用 lambda 传入，级别未开启或没有输出目标时不会求值，热路径上的日志几乎零开销。
 * - 消息必须先脱敏（[Redact]），门面不做内容检查。
 * - 线程安全：输出目标列表与最低级别用原子引用整体替换（写少读多），任意线程都可以写日志，
 *   包括原生引擎的回调线程。
 */
@OptIn(ExperimentalAtomicApi::class)
object Log {
    private val sinks = AtomicReference<List<LogSink>>(emptyList())
    private val minimum = AtomicReference(LogLevel.INFO)

    /** 低于该级别的日志直接丢弃；发布版保持 [LogLevel.INFO]，诊断时可临时设为 [LogLevel.DEBUG]。 */
    var minLevel: LogLevel
        get() = minimum.load()
        set(value) = minimum.store(value)

    /** 用 [newSinks] 替换全部输出目标；不传参数即关闭日志输出。 */
    fun install(vararg newSinks: LogSink) {
        sinks.store(newSinks.toList())
    }

    fun addSink(sink: LogSink) {
        while (true) {
            val current = sinks.load()
            if (sinks.compareAndSet(current, current + sink)) return
        }
    }

    fun removeSink(sink: LogSink) {
        while (true) {
            val current = sinks.load()
            if (sinks.compareAndSet(current, current - sink)) return
        }
    }

    /** 该级别的日志是否会被输出；拼装代价高的诊断信息前可先判断。 */
    fun isEnabled(level: LogLevel): Boolean = level >= minimum.load() && sinks.load().isNotEmpty()

    inline fun d(
        tag: String,
        throwable: Throwable? = null,
        message: () -> String,
    ) {
        if (isEnabled(LogLevel.DEBUG)) log(LogLevel.DEBUG, tag, message(), throwable)
    }

    inline fun i(
        tag: String,
        throwable: Throwable? = null,
        message: () -> String,
    ) {
        if (isEnabled(LogLevel.INFO)) log(LogLevel.INFO, tag, message(), throwable)
    }

    inline fun w(
        tag: String,
        throwable: Throwable? = null,
        message: () -> String,
    ) {
        if (isEnabled(LogLevel.WARN)) log(LogLevel.WARN, tag, message(), throwable)
    }

    inline fun e(
        tag: String,
        throwable: Throwable? = null,
        message: () -> String,
    ) {
        if (isEnabled(LogLevel.ERROR)) log(LogLevel.ERROR, tag, message(), throwable)
    }

    /** 写一条已经拼好的日志；一般用 [d]/[i]/[w]/[e]，桥接引擎回调等已有字符串的场景才直接调用。 */
    @OptIn(ExperimentalTime::class)
    fun log(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        if (level < minimum.load()) return
        val targets = sinks.load()
        if (targets.isEmpty()) return
        val record = LogRecord(Clock.System.now().toEpochMilliseconds(), level, tag, message, throwable)
        for (sink in targets) {
            // 日志失败（磁盘满、控制台关闭）不能影响业务，也不能让后面的输出目标收不到。
            try {
                sink.write(record)
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * 固定 tag 的日志器，便于在类里声明一次后反复使用：
 *
 * ```kotlin
 * private val log = Logger("signal")
 * log.i { "已连接，链路 ${path.name}" }
 * ```
 */
class Logger(
    val tag: String,
) {
    inline fun d(
        throwable: Throwable? = null,
        message: () -> String,
    ) = Log.d(tag, throwable, message)

    inline fun i(
        throwable: Throwable? = null,
        message: () -> String,
    ) = Log.i(tag, throwable, message)

    inline fun w(
        throwable: Throwable? = null,
        message: () -> String,
    ) = Log.w(tag, throwable, message)

    inline fun e(
        throwable: Throwable? = null,
        message: () -> String,
    ) = Log.e(tag, throwable, message)
}
