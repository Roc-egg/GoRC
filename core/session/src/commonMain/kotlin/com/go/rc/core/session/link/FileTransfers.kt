package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FileMessage
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.FileProtocol
import com.go.rc.core.protocol.file.SafePath
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource

enum class FileTransferState {
    /** 正在准备，或等前一批传完。 */
    WAITING,
    ACTIVE,

    /** 用户暂停的。 */
    PAUSED,

    /** 连接中断，重连后接着传。 */
    INTERRUPTED,
    DONE,

    /** 没有传完，原因见 [FileTransfer.reason]。 */
    STOPPED,
}

/** 一批文件的情况，界面据此显示。 */
data class FileTransfer(
    val id: Long,
    /** 传进本机的。 */
    val incoming: Boolean,
    /** 第一项的名字：单个文件的文件名，或文件夹名。 */
    val name: String,
    /** 选中的有几项：一个文件夹算一项。 */
    val itemCount: Int,
    /** 放进接收方的哪个文件夹；被控端被取走文件时不知道，为 null。 */
    val into: String?,
    /** 准备好之前为 0。 */
    val fileCount: Int = 0,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val state: FileTransferState = FileTransferState.WAITING,
    val reason: FileProblem? = null,
    /** 收到的第一项放在了哪里，供界面打开。 */
    val location: String? = null,
    /** 经剪贴板传的（ADR-044）：主控端自己的编号，认得出是哪一次；被控端总是 0。不是经剪贴板传的为 null。 */
    val clipboard: Long? = null,
) {
    val finished: Boolean get() = state == FileTransferState.DONE || state == FileTransferState.STOPPED
}

/** 主控端的界面能做的事；各方法都可以从任意线程调用。 */
interface RemoteFiles {
    /** 这次会话里的每一批，从旧到新。 */
    val transfers: StateFlow<List<FileTransfer>>

    /** 对方也能传文件；旧版本、没有授予时为 false，界面不显示入口。 */
    val available: StateFlow<Boolean>

    /** 对方的文件夹。连接中断时正在进行的失败（[FileProblem.INTERRUPTED]），由界面重试。 */
    val remote: FileBrowser

    /** 把本机 [path] 里的 [names] 发到对方的 [into]。 */
    fun send(
        path: String,
        names: List<String>,
        into: String,
    )

    /** 把对方 [path] 里的 [names] 取回到本机的 [into]。 */
    fun fetch(
        path: String,
        names: List<String>,
        into: String,
    )

    fun pause(id: Long)

    /** 继续；前面还有正在传的就排到最后。 */
    fun resume(id: Long)

    fun cancel(id: Long)

    /** 没有传完的从头再来一次。 */
    fun retry(id: Long)

    /** 从列表里去掉已经结束的 [id]。 */
    fun remove(id: Long)

    fun clearFinished()
}

/**
 * 会话里的文件浏览与收发（docs/03 §9.5、ADR-041）。都由主控端发起：[remote] 翻看对方的文件夹，[send] 发过去，
 * [fetch] 取回来；被控端只应答，[transfers] 让它看得见正在传什么。
 *
 * 跨连接保留：断线重连、换到直连后由 [bind] 换上新的通道，从断点继续。全部状态只在一个协程里读写：通道回调与
 * 界面操作都投进 [events]；翻看文件夹、展开清单可能很慢，另开协程做，结果再投回来，不耽误正在传的。
 * 只有会话授予 file 权限时才创建（授权在被控端执行：没有授予就根本不收这条通道）。
 */
@OptIn(ExperimentalAtomicApi::class)
class FileTransfers internal constructor(
    private val store: FileStore,
    private val controller: Boolean,
) : RemoteFiles {
    /** 与剪贴板的衔接（ADR-044）；没有授予剪贴板、或不是桌面系统时为 null，此时不收放进剪贴板的，也不给取。 */
    internal var clipboard: ClipboardLink? = null

    private val log = Logger("file")
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val queuedBytes = AtomicLong(0)
    private val clock = TimeSource.Monotonic.markNow()

    private val mutableTransfers = MutableStateFlow<List<FileTransfer>>(emptyList())

    override val transfers: StateFlow<List<FileTransfer>> = mutableTransfers.asStateFlow()

    private val mutableAvailable = MutableStateFlow(false)

    override val available: StateFlow<Boolean> = mutableAvailable.asStateFlow()

    override val remote: FileBrowser = RemoteBrowser()

    // 以下只在 run 的协程里访问。
    private lateinit var tasks: CoroutineScope
    private var link: Link? = null
    private var linkOpen = false

    /** 比当前连接新的通道上先到的消息：换到直连时，文件通道上的消息可能早于控制通道上的 switch-link。 */
    private val early = mutableListOf<Event.FromLink>()
    private var nextId = 0L

    /** 主控端发起过的每一批，重试与重连后重说都要用。 */
    private val requests = mutableMapOf<Long, Request>()

    /** 主控端要取回、还没有结束的。 */
    private val fetching = linkedSetOf<Long>()

    /** 正在展开清单的；取消时连同它的协程一起停下。 */
    private val preparing = mutableMapOf<Long, Job>()
    private val paused = mutableSetOf<Long>()
    private val outgoing = ArrayDeque<OutgoingBatch>()
    private val incoming = mutableMapOf<Long, IncomingBatch>()

    /** 结束了的，值为 null 表示传完：结束的消息可能随断线丢了，重连后要再说一遍，也不能把传完的又传一次。 */
    private val ended = mutableMapOf<Long, FileProblem?>()

    /** 主控端在等的浏览结果。 */
    private val asks = mutableMapOf<Long, Ask>()

    /** 被控端还没发完的列表与下一页的起点；只留最近几个。 */
    private val pages = linkedMapOf<Long, Pair<FileMessage.Listing, Int>>()

    /** 被控端正在处理的浏览请求；主控端去看别的了就停下，不让没人要的结果占着。 */
    private val browsing = mutableMapOf<Long, Job>()

    override fun send(
        path: String,
        names: List<String>,
        into: String,
    ) = begin(Request(incoming = false, path, names, into))

    override fun fetch(
        path: String,
        names: List<String>,
        into: String,
    ) = begin(Request(incoming = true, path, names, into))

    /** 把本机的 [paths] 放进对方的剪贴板；[tag] 记在 [FileTransfer.clipboard] 里。 */
    internal fun sendToClipboard(
        paths: List<String>,
        tag: Long,
    ) = begin(Request(incoming = false, path = "", paths.map(::baseName), into = null, clipboard = ClipboardRequest(tag, paths = paths)))

    /** 把对方第 [copy] 次复制的文件放进本机的剪贴板；[name]、[items] 是对方说的，只供显示。 */
    internal fun fetchCopied(
        copy: Long,
        name: String,
        items: Int,
        tag: Long,
    ) = begin(Request(incoming = true, path = "", listOf(name), into = null, clipboard = ClipboardRequest(tag, copy = copy, items = items)))

    private fun begin(request: Request) {
        check(controller) { "只有主控端能发起" }
        if (request.names.isNotEmpty()) events.trySend(Event.Begin(request))
    }

    override fun pause(id: Long) {
        events.trySend(Event.SetPaused(id, true))
    }

    override fun resume(id: Long) {
        events.trySend(Event.SetPaused(id, false))
    }

    override fun cancel(id: Long) {
        events.trySend(Event.Cancel(id))
    }

    override fun retry(id: Long) {
        events.trySend(Event.Retry(id))
    }

    override fun remove(id: Long) = mutableTransfers.update { list -> list.filterNot { it.id == id && it.finished } }

    override fun clearFinished() = mutableTransfers.update { list -> list.filterNot { it.finished } }

    /** 每条连接建好时就开始听：对方可能先于我们知道换了连接。 */
    internal fun listen(
        channel: RtcDataChannel,
        generation: Int,
    ) {
        channel.setListener(
            object : DataChannelListener {
                override fun onOpen() {
                    events.trySend(Event.Opened(generation))
                }

                override fun onBinary(bytes: ByteArray) {
                    // 不守规矩的对方不管窗口一直发，也不能把内存占满：超过上限的不再排队，处理到这里时取消。
                    val queued = queuedBytes.addAndFetch(bytes.size.toLong())
                    if (queued > MAX_QUEUED_BYTES) {
                        queuedBytes.addAndFetch(-bytes.size.toLong())
                        if (queued - bytes.size <= MAX_QUEUED_BYTES) events.trySend(Event.Overflow(generation))
                        return
                    }
                    events.trySend(Event.Data(generation, bytes))
                }

                override fun onText(text: String) {
                    if (text.length > FileProtocol.MAX_TEXT_BYTES) return
                    events.trySend(Event.Text(generation, text))
                }

                override fun onClosed() = Unit
            },
        )
    }

    /** 之后走这条通道，它已经经 [listen] 在听；正在传的等双方重新对上位置后继续。 */
    internal fun bind(
        channel: RtcDataChannel,
        generation: Int,
    ) {
        events.trySend(Event.Bind(Link(channel, generation)))
    }

    /** 对方在 `caps` 里声明了支持。 */
    internal fun onPeerReady() {
        events.trySend(Event.PeerReady)
    }

    internal fun start(scope: CoroutineScope) = scope.launch(store.context) { run() }

    private suspend fun run() =
        coroutineScope {
            tasks = this
            try {
                while (true) {
                    val event = events.tryReceive().getOrNull()
                    if (event != null) handle(event)
                    // 没有事件也发不出东西时才停下来等。
                    if (!pump() && event == null) handle(events.receive())
                }
            } finally {
                withContext(NonCancellable) { shutDown() }
            }
        }

    private suspend fun shutDown() {
        mutableAvailable.value = false
        events.close()
        while (true) {
            val event = events.tryReceive().getOrNull() ?: break
            if (event is Event.AskPeer) event.ask.fail(FileProblem.INTERRUPTED)
            if (event is Event.Prepared) event.result.value?.close()
        }
        failAsks()
        for (row in mutableTransfers.value) if (!row.finished) finish(row.id, FileProblem.INTERRUPTED)
    }

    private suspend fun handle(event: Event) {
        if (event is Event.FromLink) {
            val current = link?.generation ?: -1
            if (event.generation > current) {
                early += event
                return
            }
            if (event is Event.Data) queuedBytes.addAndFetch(-event.bytes.size.toLong())
            if (event.generation < current) return
        }
        when (event) {
            is Event.Opened -> {
                linkOpen = true
                onReady()
            }

            is Event.Text -> {
                FileProtocol.decode(event.text)?.let { onMessage(it) }
            }

            is Event.Data -> {
                onData(event.bytes)
            }

            is Event.Overflow -> {
                incoming.keys.toList().forEach { stop(it, FileProblem.INVALID) }
            }

            is Event.Bind -> {
                onBind(event.link)
            }

            Event.PeerReady -> {
                mutableAvailable.value = true
                onReady()
            }

            is Event.Begin -> {
                onBegin(event.request)
            }

            is Event.Prepared -> {
                onPrepared(event)
            }

            is Event.SetPaused -> {
                setPaused(event.id, event.paused)
            }

            is Event.Cancel -> {
                if (isRunning(event.id)) stop(event.id, FileProblem.CANCELED)
            }

            is Event.Retry -> {
                val request = requests[event.id] ?: return
                if (ended[event.id] == null) return
                remove(event.id)
                onBegin(request)
            }

            is Event.AskPeer -> {
                onAsk(event)
            }

            is Event.Forget -> {
                val id = asks.entries.firstOrNull { it.value === event.ask }?.key ?: return
                asks.remove(id)
                post(FileMessage.Cancel(id, FileProblem.CANCELED.code))
            }

            is Event.Served -> {
                onServed(event)
            }
        }
    }

    // ---- 连接 ----

    private suspend fun onBind(next: Link) {
        link = next
        linkOpen = false
        failAsks()
        pages.clear()
        browsing.values.forEach { it.cancel() }
        browsing.clear()
        for (batch in outgoing) {
            batch.offered = false
            batch.accepted = false
        }
        for (batch in incoming.values) batch.active = false
        showAll(FileTransferState.ACTIVE, FileTransferState.INTERRUPTED)
        val replay = early.toList()
        early.clear()
        for (event in replay) handle(event)
    }

    private fun isReady() = linkOpen && mutableAvailable.value

    /** 通道通了、对方也支持：把旧连接上可能丢了的重说一遍，再从断点继续。重复的由对方按编号认出来。 */
    private fun onReady() {
        if (!isReady()) return
        showAll(FileTransferState.INTERRUPTED, FileTransferState.WAITING)
        if (controller) {
            for ((id, problem) in ended) post(ending(id, problem))
            for (id in fetching) {
                post(requests.getValue(id).toFetch(id))
            }
            // 断线期间可能暂停过，也可能又继续了，两种都要说。
            for (row in mutableTransfers.value) if (!row.finished) post(FileMessage.Pause(row.id, row.id in paused))
        }
        advance()
    }

    private fun post(message: FileMessage): Boolean {
        if (!isReady()) return false
        val text = FileProtocol.encode(message)
        // 超过数据通道单条消息的上限会让整条连接出错。
        if (text.length * 3L > FileProtocol.MAX_TEXT_BYTES && text.encodeToByteArray().size > FileProtocol.MAX_TEXT_BYTES) return false
        return link?.channel?.send(text) == true
    }

    // ---- 一批的开始与结束 ----

    private suspend fun onBegin(request: Request) {
        val id = allocateId()
        requests[id] = request
        val name = SafePath.segments(request.names.first()).first()
        val items = request.clipboard?.items ?: request.names.size
        mutableTransfers.update { it + FileTransfer(id, request.incoming, name, items, request.into, clipboard = request.clipboard?.tag) }
        if (!request.incoming) {
            val paths = request.clipboard?.paths
            prepare(id, request.names.size, request.into, toClipboard = paths != null) {
                if (paths == null) store.open(request.path, request.names) else clipboardStore().open(paths)
            }
            return
        }
        val message = request.toFetch(id)
        if (FileProtocol.encode(message).encodeToByteArray().size > FileProtocol.MAX_TEXT_BYTES) {
            finish(id, FileProblem.TOO_MANY)
            return
        }
        fetching += id
        // 连接正断着也没关系：接通后会把还没传完的再说一遍。
        post(message)
    }

    private fun Request.toFetch(id: Long) =
        if (clipboard == null) FileMessage.Fetch(id, path, names) else FileMessage.Fetch(id, path = "", emptyList(), clipboard.copy)

    private fun clipboardStore() = store.clipboard ?: throw FileStoreException(FileProblem.INVALID)

    /** [open] 展开清单要走遍整个文件夹，另开协程做。 */
    private fun prepare(
        id: Long,
        items: Int,
        into: String?,
        toClipboard: Boolean = false,
        urgent: Boolean = toClipboard,
        open: suspend () -> List<OutgoingFile>,
    ) {
        preparing[id] =
            tasks.launch {
                val result =
                    attempt(FileProblem.READ_FAILED) {
                        val files = open()
                        if (files.isEmpty()) throw FileStoreException(FileProblem.NOT_FOUND)
                        val batch = OutgoingBatch(id, files, items, into, toClipboard)
                        if (!FileProtocol.isAcceptable(batch.offer)) {
                            batch.close()
                            throw FileStoreException(FileProblem.TOO_MANY)
                        }
                        batch
                    }
                // 会话已经结束、没有人来取时也要清掉。
                if (events.trySend(Event.Prepared(id, result, urgent)).isFailure) withContext(NonCancellable) { result.value?.close() }
            }
    }

    private suspend fun onPrepared(event: Event.Prepared) {
        val batch = event.result.value
        when {
            // 准备期间已经取消了。
            preparing.remove(event.id) == null -> {
                batch?.close()
            }

            batch == null -> {
                stop(event.id, event.result.problem ?: FileProblem.READ_FAILED)
            }

            else -> {
                if (event.urgent) {
                    // 用户正等着粘贴：先传这一批，正在传的让一让。
                    current()?.let { waiting -> show(waiting.id) { copy(state = FileTransferState.WAITING, bytesPerSecond = 0) } }
                    outgoing.addFirst(batch)
                } else {
                    outgoing.addLast(batch)
                }
                show(event.id) { copy(fileCount = batch.offer.files, totalBytes = batch.offer.bytes - batch.offer.manifest) }
                log.i { "发送 ${batch.offer.files} 个文件，共 ${batch.offer.bytes} 字节" }
                advance()
            }
        }
    }

    private fun isRunning(id: Long) = id in preparing || id in fetching || id in incoming || outgoing.any { it.id == id }

    private suspend fun finish(
        id: Long,
        problem: FileProblem?,
    ) {
        preparing.remove(id)?.cancel()
        fetching -= id
        paused -= id
        outgoing.firstOrNull { it.id == id }?.let {
            outgoing.remove(it)
            it.close()
        }
        val received = incoming.remove(id)
        received?.close()
        ended[id] = problem
        log.i { if (problem == null) "文件传输完成" else "文件传输停止：${problem.code}" }
        show(id) {
            copy(
                state = if (problem == null) FileTransferState.DONE else FileTransferState.STOPPED,
                doneBytes = if (problem == null) totalBytes else doneBytes,
                bytesPerSecond = 0,
                reason = problem,
                location = received?.published?.firstOrNull(),
            )
        }
    }

    private suspend fun stop(
        id: Long,
        problem: FileProblem,
    ) {
        post(FileMessage.Cancel(id, problem.code))
        finish(id, problem)
        advance()
    }

    private fun ending(
        id: Long,
        problem: FileProblem?,
    ): FileMessage = if (problem == null) FileMessage.Done(id) else FileMessage.Cancel(id, problem.code)

    private fun setPaused(
        id: Long,
        value: Boolean,
    ) {
        if (!isRunning(id) || value == id in paused) return
        if (value) {
            paused += id
        } else {
            paused -= id
            // 排到最后，不把暂停期间开始传的那一批挤下来。
            outgoing.firstOrNull { it.id == id }?.let {
                outgoing.remove(it)
                outgoing.addLast(it)
                it.meter.restart(it.acked, nowMicros())
            }
            incoming[id]?.let { it.meter.restart(it.received, nowMicros()) }
        }
        incoming[id]?.active = false
        val resting = if (isReady()) FileTransferState.WAITING else FileTransferState.INTERRUPTED
        show(id) { copy(state = if (value) FileTransferState.PAUSED else resting, bytesPerSecond = 0) }
        if (controller) post(FileMessage.Pause(id, value))
        advance()
    }

    // ---- 发送 ----

    /** 同一时间只传一批：没有暂停的里面排在最前的。 */
    private fun current(): OutgoingBatch? = outgoing.firstOrNull { it.id !in paused }

    /** 轮到的那一批还没告诉对方就告诉它（换了连接后重说一次，表示续传）。 */
    private fun advance() {
        val batch = current() ?: return
        if (!batch.offered) batch.offered = post(batch.offer)
        if (batch.accepted) {
            // 被插队过的接着传：等的那段时间不算进速度。
            show(batch.id) {
                if (state != FileTransferState.ACTIVE) batch.meter.restart(batch.acked, nowMicros())
                copy(state = FileTransferState.ACTIVE)
            }
        }
    }

    /** 能发就发一块，返回是否发了。 */
    private suspend fun pump(): Boolean {
        val batch = current()?.takeIf { it.accepted } ?: return false
        val channel = link?.channel?.takeIf { linkOpen } ?: return false
        if (batch.sent >= batch.offer.bytes) return false
        if (batch.sent - batch.acked >= batch.window.limit) {
            batch.window.onBlocked()
            return false
        }
        val chunk = guarded(batch.id, FileProblem.READ_FAILED) { batch.next() } ?: return true
        // 通道已经关了：等换上新的连接再续传。
        if (!channel.send(chunk.first)) return false
        batch.sent += chunk.second
        batch.marks.addLast(batch.sent to nowMicros())
        return true
    }

    private suspend fun onAccept(message: FileMessage.Accept) {
        val batch = outgoing.firstOrNull { it.id == message.id && it.offered && !it.accepted } ?: return
        if (message.offset !in 0..batch.offer.bytes) {
            stop(batch.id, FileProblem.INVALID)
            return
        }
        batch.restart(message.offset)
        batch.meter.restart(message.offset, nowMicros())
        show(batch.id) { copy(doneBytes = contentBytes(batch.offer, message.offset)) }
        advance()
    }

    private suspend fun onAck(message: FileMessage.Ack) {
        val batch = outgoing.firstOrNull { it.id == message.id && it.accepted } ?: return
        if (message.received !in batch.acked..batch.sent) {
            stop(batch.id, FileProblem.INVALID)
            return
        }
        batch.acked = message.received
        var sentAt: Long? = null
        while (batch.marks.isNotEmpty() && batch.marks.first().first <= message.received) sentAt = batch.marks.removeFirst().second
        val now = nowMicros()
        sentAt?.let { batch.window.onAck(now - it, now) }
        progress(batch.offer, batch.meter, batch.acked, now)
    }

    /** 被控端：主控端要取文件。重连后重说的按编号认出来。 */
    private fun onFetch(message: FileMessage.Fetch) {
        val id = message.id
        when {
            controller || isRunning(id) -> {}

            id in ended -> {
                post(ending(id, ended[id]))
            }

            message.clipboard == null && message.names.isEmpty() -> {
                post(FileMessage.Cancel(id, FileProblem.INVALID.code))
            }

            outgoing.size + preparing.size >= MAX_BATCHES -> {
                post(FileMessage.Cancel(id, FileProblem.BUSY.code))
            }

            message.clipboard != null -> {
                // 只给自己公布过的那一次；之后又复制了别的就不给了。
                val paths = message.clipboard?.let { clipboard?.copied(it) }
                if (paths == null) {
                    post(FileMessage.Cancel(id, FileProblem.NOT_FOUND.code))
                    return
                }
                val row = FileTransfer(id, incoming = false, baseName(paths.first()), paths.size, into = null, clipboard = 0)
                mutableTransfers.update { it + row }
                prepare(id, paths.size, into = null, urgent = true) { clipboardStore().open(paths) }
            }

            else -> {
                val name = SafePath.segments(message.names.first()).first()
                mutableTransfers.update { it + FileTransfer(id, incoming = false, name, message.names.size, into = null) }
                prepare(id, message.names.size, into = null) { store.open(message.path, message.names) }
            }
        }
    }

    // ---- 接收 ----

    private suspend fun onOffer(offer: FileMessage.Offer) {
        val id = offer.id
        val known = incoming[id]
        // 主控端没有要过的一律不收；被控端不接受与取回的那些撞上的编号。
        val unexpected = if (controller) id !in fetching else known == null && isRunning(id)
        when {
            id in ended -> {
                post(ending(id, ended[id]))
            }

            unexpected -> {}

            known != null -> {
                if (known.offer == offer) accept(known) else stop(id, FileProblem.INVALID)
            }

            !FileProtocol.isAcceptable(offer) -> {
                refuse(id, FileProblem.INVALID)
            }

            incoming.size >= MAX_BATCHES -> {
                refuse(id, FileProblem.BUSY)
            }

            else -> {
                startReceiving(offer)
            }
        }
    }

    private suspend fun startReceiving(offer: FileMessage.Offer) {
        val request = requests[offer.id]
        val into = if (controller) request?.into else offer.into
        val toClipboard = if (controller) request?.clipboard != null else offer.clipboard
        if (if (toClipboard) store.clipboard == null || clipboard == null else into == null) {
            refuse(offer.id, FileProblem.INVALID)
            return
        }
        val content = offer.bytes - offer.manifest
        if (!controller) {
            val name = SafePath.segments(offer.name).first()
            val row = FileTransfer(offer.id, incoming = true, name, offer.items, into, clipboard = if (toClipboard) 0 else null)
            mutableTransfers.update { it + row }
        }
        show(offer.id) { copy(fileCount = offer.files, totalBytes = content) }
        log.i { "接收 ${offer.files} 个文件，共 $content 字节" }
        val inbox =
            guarded(offer.id, FileProblem.WRITE_FAILED) {
                if (toClipboard) clipboardStore().receive(content) else store.receive(into.orEmpty(), content)
            } ?: return
        // 从对方剪贴板取的不知道会有哪些名字；放在单独的临时文件夹里，也混不到用户的文件中间去。
        val wanted = request?.takeIf { !toClipboard }?.names?.mapTo(mutableSetOf()) { SafePath.segments(it).first() }
        val batch = IncomingBatch(offer, inbox, wanted, toClipboard)
        incoming[offer.id] = batch
        accept(batch)
    }

    private suspend fun refuse(
        id: Long,
        problem: FileProblem,
    ) {
        if (controller) stop(id, problem) else post(FileMessage.Cancel(id, problem.code))
    }

    private fun accept(batch: IncomingBatch) {
        batch.meter.restart(batch.received, nowMicros())
        batch.acked = batch.received
        post(FileMessage.Accept(batch.offer.id, batch.received))
    }

    private suspend fun onData(bytes: ByteArray) {
        val chunk = FileProtocol.decodeChunk(bytes) ?: return
        val batch = incoming[chunk.id] ?: return
        val offer = batch.offer
        if (chunk.offset != batch.received || chunk.data.size > offer.bytes - batch.received) {
            stop(offer.id, FileProblem.INVALID)
            return
        }
        guarded(offer.id, FileProblem.WRITE_FAILED) { batch.write(chunk.data) } ?: return
        if (batch.complete) {
            if (batch.toClipboard) {
                // 写进剪贴板以后才算完：主控端一收到就会替用户按粘贴。
                guarded(offer.id, FileProblem.WRITE_FAILED) {
                    if (clipboard?.place(batch.published) != true) throw FileStoreException(FileProblem.BUSY)
                } ?: return
            }
            post(FileMessage.Done(offer.id))
            finish(offer.id, null)
            return
        }
        if (!batch.active && offer.id !in paused) {
            batch.active = true
            show(offer.id) { copy(state = FileTransferState.ACTIVE) }
        }
        // 队列里还有就先处理完再一起确认；攒太多会让发送方以为线路在排队。
        if (queuedBytes.load() == 0L || batch.received - batch.acked >= ACK_BYTES) {
            batch.acked = batch.received
            post(FileMessage.Ack(offer.id, batch.received))
            progress(offer, batch.meter, batch.received, nowMicros())
        }
    }

    // ---- 浏览 ----

    private fun onAsk(event: Event.AskPeer) {
        val id = allocateId()
        if (post(event.request(id))) asks[id] = event.ask else event.ask.fail(FileProblem.INTERRUPTED)
    }

    private fun failAsks() {
        asks.values.forEach { it.fail(FileProblem.INTERRUPTED) }
        asks.clear()
    }

    private fun onListing(message: FileMessage.Listing) {
        val ask = asks[message.id] ?: return
        ask.entries += message.entries
        // 对方可能一直说“还有”：到上限就不再要。
        if (message.more && message.entries.isNotEmpty() && ask.entries.size < FileProtocol.MAX_LISTED) {
            post(FileMessage.More(message.id))
            return
        }
        asks.remove(message.id)
        ask.reply.complete(message.copy(entries = ask.entries, truncated = message.truncated || message.more))
    }

    /** 被控端：翻看文件夹可能很慢（网络磁盘、系统在问用户是否允许），另开协程做。 */
    private fun serve(
        id: Long,
        work: suspend () -> FileMessage,
    ) {
        if (controller) return
        if (browsing.size >= MAX_SERVING) {
            post(FileMessage.Failed(id, FileProblem.BUSY.code))
            return
        }
        browsing[id] = tasks.launch { events.trySend(Event.Served(id, attempt(FileProblem.READ_FAILED, work))) }
    }

    private fun onServed(event: Event.Served) {
        if (browsing.remove(event.id) == null) return
        when (val message = event.result.value) {
            null -> {
                post(FileMessage.Failed(event.id, (event.result.problem ?: FileProblem.READ_FAILED).code))
            }

            is FileMessage.Listing -> {
                if (pages.size >= MAX_SERVING) pages.remove(pages.keys.first())
                pages[event.id] = message to 0
                postPage(event.id)
            }

            else -> {
                post(message)
            }
        }
    }

    private fun postPage(id: Long) {
        val (listing, from) = pages.remove(id) ?: return
        var to = from
        var nameBytes = 0
        while (to < listing.entries.size && to - from < FileProtocol.PAGE_ENTRIES && nameBytes < PAGE_NAME_BYTES) {
            nameBytes += listing.entries[to].name.length * 3
            to += 1
        }
        val more = to < listing.entries.size
        if (more) pages[id] = listing to to
        post(listing.copy(entries = listing.entries.subList(from, to), more = more, truncated = listing.truncated && !more))
    }

    private inner class RemoteBrowser : FileBrowser {
        override suspend fun places(): List<FilePlace> =
            (ask { FileMessage.Places(it) } as? FileMessage.PlaceList ?: throw FileStoreException(FileProblem.INVALID)).places

        override suspend fun list(
            path: String,
            name: String?,
        ): FolderListing {
            val reply =
                ask { FileMessage.ListFolder(it, path, name) } as? FileMessage.Listing ?: throw FileStoreException(FileProblem.INVALID)
            return FolderListing(
                reply.path,
                reply.parent,
                reply.entries,
                reply.truncated,
                reply.photos,
                reply.readOnly,
                DeleteKind.of(reply.deletes),
            )
        }

        override suspend fun createFolder(
            path: String,
            name: String,
        ): String =
            (ask { FileMessage.CreateFolder(it, path, name) } as? FileMessage.Created ?: throw FileStoreException(FileProblem.INVALID)).name

        override suspend fun delete(
            path: String,
            names: List<String>,
        ) {
            // 勾了几千项时一条消息放不下；分开也不容易等到超时。
            for (part in names.chunked(DELETE_CHUNK)) {
                if (ask { FileMessage.Delete(it, path, part) } !is FileMessage.Deleted) throw FileStoreException(FileProblem.INVALID)
            }
        }

        private suspend fun ask(request: (Long) -> FileMessage): FileMessage {
            check(controller) { "只有主控端能浏览对方" }
            val ask = Ask()
            if (events.trySend(Event.AskPeer(request, ask)).isFailure) throw FileStoreException(FileProblem.INTERRUPTED)
            try {
                return withTimeoutOrNull(ASK_TIMEOUT_MILLIS) { ask.reply.await() } ?: throw FileStoreException(FileProblem.INTERRUPTED)
            } finally {
                // 用户已经去看别的文件夹了，后面的页不用再要。
                if (!ask.reply.isCompleted) events.trySend(Event.Forget(ask))
            }
        }
    }

    // ---- 双方 ----

    private suspend fun onMessage(message: FileMessage) {
        // 能在这条通道上说话就是支持；`caps` 走另一条通道，可能后到。
        if (!mutableAvailable.value) {
            mutableAvailable.value = true
            onReady()
        }
        when (message) {
            is FileMessage.Places -> {
                serve(message.id) { FileMessage.PlaceList(message.id, store.places()) }
            }

            is FileMessage.ListFolder -> {
                serve(message.id) {
                    val listing = store.list(message.path, message.name)
                    FileMessage.Listing(
                        message.id,
                        listing.path,
                        listing.parent,
                        listing.entries,
                        truncated = listing.truncated,
                        photos = listing.photos,
                        readOnly = listing.readOnly,
                        deletes = listing.deletes?.code,
                    )
                }
            }

            is FileMessage.More -> {
                postPage(message.id)
            }

            is FileMessage.CreateFolder -> {
                serve(message.id) { FileMessage.Created(message.id, store.createFolder(message.path, message.name)) }
            }

            is FileMessage.Listing -> {
                onListing(message)
            }

            is FileMessage.Delete -> {
                serve(message.id) {
                    if (message.names.isEmpty()) throw FileStoreException(FileProblem.INVALID)
                    store.delete(message.path, message.names)
                    log.i { "对方删除了 ${message.names.size} 项" }
                    FileMessage.Deleted(message.id)
                }
            }

            is FileMessage.PlaceList, is FileMessage.Created, is FileMessage.Deleted -> {
                asks.remove(message.id)?.reply?.complete(message)
            }

            is FileMessage.Failed -> {
                asks.remove(message.id)?.fail(FileProblem.of(message.reason))
            }

            is FileMessage.Fetch -> {
                onFetch(message)
            }

            is FileMessage.Offer -> {
                onOffer(message)
            }

            is FileMessage.Accept -> {
                onAccept(message)
            }

            is FileMessage.Ack -> {
                onAck(message)
            }

            is FileMessage.Done -> {
                if (outgoing.none { it.id == message.id }) return
                finish(message.id, null)
                advance()
            }

            is FileMessage.Pause -> {
                if (!controller) setPaused(message.id, message.paused)
            }

            is FileMessage.Cancel -> {
                pages.remove(message.id)
                browsing.remove(message.id)?.cancel()
                if (!isRunning(message.id)) return
                finish(message.id, FileProblem.of(message.reason))
                advance()
            }
        }
    }

    private class Attempt<T : Any>(
        val value: T?,
        val problem: FileProblem?,
    )

    /** 宿主的读写出任何错都只影响这一件事，不能连会话一起断开。 */
    private suspend fun <T : Any> attempt(
        fallback: FileProblem,
        block: suspend () -> T,
    ): Attempt<T> =
        try {
            Attempt(block(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val problem = (e as? FileStoreException)?.problem ?: fallback
            // 系统的错误信息里带着文件路径，不写进日志（docs/05 §6）。
            log.w { "文件操作没有成功（${problem.code}，${(e.cause ?: e)::class.simpleName}）" }
            Attempt(null, problem)
        }

    /** 出错时停掉 [id] 这一批并返回 null。 */
    private suspend fun <T : Any> guarded(
        id: Long,
        fallback: FileProblem,
        block: suspend () -> T,
    ): T? {
        val result = attempt(fallback, block)
        result.problem?.let { stop(id, it) }
        return result.value
    }

    private fun allocateId(): Long = nextId.also { nextId = (nextId + 2) and 0xFFFF_FFFFL }

    private fun nowMicros() = clock.elapsedNow().inWholeMicroseconds

    private fun contentBytes(
        offer: FileMessage.Offer,
        position: Long,
    ) = (position - offer.manifest).coerceAtLeast(0)

    private fun show(
        id: Long,
        change: FileTransfer.() -> FileTransfer,
    ) = mutableTransfers.update { list -> list.map { if (it.id == id && !it.finished) it.change() else it } }

    private fun showAll(
        from: FileTransferState,
        to: FileTransferState,
    ) = mutableTransfers.update { list -> list.map { if (it.state == from) it.copy(state = to, bytesPerSecond = 0) else it } }

    private fun progress(
        offer: FileMessage.Offer,
        meter: SpeedMeter,
        position: Long,
        now: Long,
    ) {
        if (!meter.update(position, now)) return
        show(offer.id) {
            copy(
                doneBytes = contentBytes(offer, position),
                // 暂停后还在路上的那些照样算进度，但不再显示速度。
                bytesPerSecond = if (state == FileTransferState.ACTIVE) meter.bytesPerSecond else 0,
            )
        }
    }

    private class Link(
        val channel: RtcDataChannel,
        val generation: Int,
    )

    private class Request(
        val incoming: Boolean,
        val path: String,
        val names: List<String>,
        val into: String?,
        val clipboard: ClipboardRequest? = null,
    )

    /** 经剪贴板传的（ADR-044）：发送时为 [paths]，取回时为对方的第 [copy] 次复制。 */
    private class ClipboardRequest(
        val tag: Long,
        val paths: List<String>? = null,
        val copy: Long? = null,
        val items: Int = paths?.size ?: 1,
    )

    /** 一次浏览请求；[entries] 攒着已经收到的各页。 */
    private class Ask {
        val reply = CompletableDeferred<FileMessage>()
        val entries = mutableListOf<FileInfo>()

        fun fail(problem: FileProblem) {
            reply.completeExceptionally(FileStoreException(problem))
        }
    }

    private sealed interface Event {
        sealed interface FromLink : Event {
            val generation: Int
        }

        class Opened(
            override val generation: Int,
        ) : FromLink

        class Text(
            override val generation: Int,
            val text: String,
        ) : FromLink

        class Data(
            override val generation: Int,
            val bytes: ByteArray,
        ) : FromLink

        class Overflow(
            override val generation: Int,
        ) : FromLink

        class Bind(
            val link: Link,
        ) : Event

        data object PeerReady : Event

        class Begin(
            val request: Request,
        ) : Event

        class Prepared(
            val id: Long,
            val result: Attempt<OutgoingBatch>,
            /** 排在别的前面。 */
            val urgent: Boolean,
        ) : Event

        class SetPaused(
            val id: Long,
            val paused: Boolean,
        ) : Event

        class Cancel(
            val id: Long,
        ) : Event

        class Retry(
            val id: Long,
        ) : Event

        class AskPeer(
            val request: (Long) -> FileMessage,
            val ask: Ask,
        ) : Event

        class Forget(
            val ask: Ask,
        ) : Event

        class Served(
            val id: Long,
            val result: Attempt<FileMessage>,
        ) : Event
    }

    private companion object {
        /** 已收到、还没处理的数据上限；大于发送方的最大窗口，守规矩的对方到不了。 */
        const val MAX_QUEUED_BYTES = 32L * 1024 * 1024
        const val ACK_BYTES = 128L * 1024

        /** 被控端同时处理的浏览请求。 */
        const val MAX_SERVING = 8

        /** 一次请求删除几项。 */
        const val DELETE_CHUNK = 200

        /** 每个方向没有结束的批数：每一批都占着清单与打开的文件。 */
        const val MAX_BATCHES = 64

        /** 一页里名字的大致字节数；转义后也不会超过单条消息的上限。 */
        const val PAGE_NAME_BYTES = 32 * 1024

        /** 等得久一点：macOS 第一次访问“下载”“文稿”时会在对方屏幕上问，要等用户点。 */
        const val ASK_TIMEOUT_MILLIS = 60_000L
    }
}
