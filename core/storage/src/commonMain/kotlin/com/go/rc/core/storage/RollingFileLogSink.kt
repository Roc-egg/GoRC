package com.go.rc.core.storage

import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.log.LogSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.io.Sink
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * 把日志写入 `<directory>/gorc.log`，超过 [maxFileBytes] 时轮转为 `gorc.1.log` … `gorc.<maxFiles-1>.log`，
 * 最多保留 [maxFiles] 个文件（默认 5 × 2 MB，docs/02 §8）。
 *
 * [write] 只把记录放进有界队列就返回，不在调用线程做文件操作：引擎回调线程也会写日志，不能被磁盘拖住。
 * 队列满时丢弃新到的记录；写文件失败时静默丢弃，不向调用方抛异常（日志故障不能影响会话）。
 * 记录内容由调用方保证已脱敏（docs/05 §6）。
 */
class RollingFileLogSink(
    directory: String,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
) : LogSink {
    private val directory = Path(directory)

    // 满时 write 的 trySend 失败即丢弃该条；flush 用挂起的 send，保证刷盘标记一定入队。
    private val queue = Channel<Item>(QUEUE_CAPACITY)
    private val scope = CoroutineScope(SupervisorJob() + storageIoDispatcher)
    private var sink: Sink? = null
    private var currentBytes = 0L

    init {
        require(maxFiles >= 1 && maxFileBytes > 0) { "滚动日志参数不合法" }
        scope.launch { drain() }
    }

    override fun write(record: LogRecord) {
        queue.trySend(Item.Record(record))
    }

    /** 等待此前提交的记录全部写入文件；用于导出诊断日志前与测试。 */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        try {
            queue.send(Item.Flush(done))
        } catch (e: ClosedSendChannelException) {
            return
        }
        done.await()
    }

    /** 停止接收新记录；已排队的记录写完后关闭文件。 */
    fun close() {
        queue.close()
    }

    private suspend fun drain() {
        for (item in queue) {
            handle(item)
            // 一批记录写完再刷盘，减少系统调用。
            while (true) {
                val next = queue.tryReceive().getOrNull() ?: break
                handle(next)
            }
            runCatching { sink?.flush() }
        }
        runCatching { sink?.close() }
        sink = null
    }

    private fun handle(item: Item) {
        when (item) {
            is Item.Record -> {
                runCatching { append(format(item.record)) }.onFailure { closeQuietly() }
            }

            is Item.Flush -> {
                runCatching { sink?.flush() }
                item.done.complete(Unit)
            }
        }
    }

    private fun append(line: String) {
        val bytes = line.encodeToByteArray()
        if (sink == null) open()
        if (currentBytes > 0 && currentBytes + bytes.size > maxFileBytes) {
            rotate()
            open()
        }
        sink!!.write(bytes)
        currentBytes += bytes.size
    }

    private fun open() {
        SystemFileSystem.createDirectories(directory)
        val file = fileAt(0)
        currentBytes = SystemFileSystem.metadataOrNull(file)?.size ?: 0L
        sink = SystemFileSystem.sink(file, append = true).buffered()
    }

    /** gorc.log → gorc.1.log → … → gorc.<maxFiles-1>.log，最旧的一个被删除。 */
    private fun rotate() {
        closeQuietly()
        val oldest = fileAt(maxFiles - 1)
        SystemFileSystem.delete(oldest, mustExist = false)
        for (index in maxFiles - 2 downTo 0) {
            val from = fileAt(index)
            if (SystemFileSystem.exists(from)) SystemFileSystem.atomicMove(from, fileAt(index + 1))
        }
        if (maxFiles == 1) SystemFileSystem.delete(fileAt(0), mustExist = false)
        currentBytes = 0
    }

    private fun closeQuietly() {
        runCatching { sink?.close() }
        sink = null
    }

    private fun fileAt(index: Int): Path = Path(directory, if (index == 0) "$BASE_NAME.log" else "$BASE_NAME.$index.log")

    private sealed interface Item {
        class Record(
            val record: LogRecord,
        ) : Item

        class Flush(
            val done: CompletableDeferred<Unit>,
        ) : Item
    }

    companion object {
        const val DEFAULT_MAX_FILES = 5
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024 * 1024
        private const val QUEUE_CAPACITY = 1024
        private const val BASE_NAME = "gorc"

        /** 一行一条：`2026-12-16T09:08:29.715Z I/engine: 消息`；异常只记类型与消息（LogRecord 约定）。 */
        @OptIn(ExperimentalTime::class)
        internal fun format(record: LogRecord): String =
            buildString {
                append(Instant.fromEpochMilliseconds(record.timestampMillis).toString())
                append(' ')
                append(record.level.letter)
                append('/')
                append(record.tag)
                append(": ")
                append(record.message.replace('\n', ' '))
                record.throwable?.let {
                    append(" (")
                        .append(it::class.simpleName)
                        .append(": ")
                        .append(it.message)
                        .append(')')
                }
                append('\n')
            }

        private val LogLevel.letter: Char
            get() =
                when (this) {
                    LogLevel.DEBUG -> 'D'
                    LogLevel.INFO -> 'I'
                    LogLevel.WARN -> 'W'
                    LogLevel.ERROR -> 'E'
                }
    }
}
