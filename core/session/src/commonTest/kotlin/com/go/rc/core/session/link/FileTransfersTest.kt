package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileEntry
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FileMessage
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.FileProtocol
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FileTransfersTest {
    @Test
    fun sentItemsArriveIntactAndFoldersAppearOnlyWhenComplete() =
        pair { controller, controlled ->
            val files =
                listOf(
                    controller.store.put("照片/a.jpg", bytes(200_000), modified = 77),
                    controller.store.put("照片/空.txt", bytes(0)),
                    controller.store.put("照片/子目录/b.jpg", bytes(5)),
                    controller.store.put("说明.txt", bytes(70_000)),
                    controller.store.put("空.bin", bytes(0)),
                )
            controller.store.folders += "照片/空的"
            controller.store.folders += "全空"
            controller.transfers.send(HERE, listOf("照片", "说明.txt", "空.bin", "全空"), "/对方/资料")
            runCurrent()
            val arrived = controlled.store.published
            assertEquals(files.associate { it.path to it.content.toList() }, arrived.mapValues { it.value.toList() })
            assertEquals(listOf("照片", "说明.txt", "空.bin", "全空"), controlled.store.order)
            assertEquals(listOf(listOf("照片", "空的"), listOf("全空")), controlled.store.createdFolders)
            assertEquals("/对方/资料" to 77L, controlled.store.into to controlled.store.modified["照片/a.jpg"])
            val sent = controller.only()
            assertEquals(FileTransferState.DONE to 270_005L, sent.state to sent.doneBytes)
            assertEquals(listOf<Any?>("照片", 7, 4, "/对方/资料"), listOf(sent.name, sent.fileCount, sent.itemCount, sent.into))
            val received = controlled.only()
            assertTrue(received.incoming && received.state == FileTransferState.DONE && received.location == "/对方/资料/照片")
            assertTrue(files.all { it.closed } && controlled.store.closed == 1)
        }

    @Test
    fun fetchedItemsLandWhereTheControllerChose() =
        pair { controller, controlled ->
            val file = controlled.store.put("备份.zip", bytes(300_000))
            controller.transfers.fetch(HERE, listOf("备份.zip"), "/本机/下载")
            runCurrent()
            assertContentEquals(file.content, controller.store.published["备份.zip"])
            assertEquals("/本机/下载", controller.store.into)
            val row = controller.only()
            assertTrue(row.incoming && row.state == FileTransferState.DONE && row.location == "/本机/下载/备份.zip")
            // 被取走的一方也看得见，但不知道对方放在哪里。
            val taken = controlled.only()
            assertEquals(
                listOf<Any?>("备份.zip", false, null, FileTransferState.DONE),
                listOf(taken.name, taken.incoming, taken.into, taken.state),
            )
        }

    @Test
    fun bothDirectionsRunAtTheSameTime() =
        pair { controller, controlled ->
            val up = controller.store.put("up", bytes(500_000))
            val down = controlled.store.put("down", bytes(400_000))
            controller.transfers.send(HERE, listOf("up"), THERE)
            controller.transfers.fetch(HERE, listOf("down"), THERE)
            runCurrent()
            assertContentEquals(up.content, controlled.store.published["up"])
            assertContentEquals(down.content, controller.store.published["down"])
        }

    /** 暂停的让出位置；继续时排到最后，不把正在传的挤下来。 */
    @Test
    fun aPausedTransferLetsTheNextOneRun() {
        for (fetch in listOf(false, true)) {
            pair { controller, controlled ->
                val source = if (fetch) controlled.store else controller.store
                val target = if (fetch) controller.store else controlled.store
                val big = source.put("big", bytes(1_000_000), pauseAt = 300_000)
                source.put("small", bytes(10))
                val start = if (fetch) controller.transfers::fetch else controller.transfers::send
                start(HERE, listOf("big"), THERE)
                start(HERE, listOf("small"), THERE)
                runCurrent()
                assertEquals(listOf(FileTransferState.ACTIVE, FileTransferState.WAITING), controller.states())
                val id = controller.rows().first().id
                controller.transfers.pause(id)
                runCurrent()
                big.gate.complete(Unit)
                runCurrent()
                assertEquals(listOf(FileTransferState.PAUSED, FileTransferState.DONE), controller.states(), "取回：$fetch")
                assertEquals(FileTransferState.PAUSED, controlled.rows().first().state)
                assertEquals(setOf("small"), target.published.keys)
                // 暂停状态跨连接保留。
                connect(controller, controlled)
                runCurrent()
                assertEquals(FileTransferState.PAUSED, controller.states().first())
                controller.transfers.resume(id)
                runCurrent()
                assertEquals(listOf(FileTransferState.DONE, FileTransferState.DONE), controller.states())
                assertContentEquals(big.content, target.published["big"])
            }
        }
    }

    /** 断线后换上新的通道：从已写入的位置接着传，已经传过的不再传一遍。 */
    @Test
    fun resumesOnANewConnection() {
        for (fetch in listOf(false, true)) {
            pair { controller, controlled ->
                val file = (if (fetch) controlled else controller).store.put("big", bytes(3_000_000))
                connected!!.dropAfterBytes = 1_000_000
                if (fetch) controller.transfers.fetch(HERE, listOf("big"), THERE) else controller.transfers.send(HERE, listOf("big"), THERE)
                runCurrent()
                assertEquals(FileTransferState.ACTIVE, controller.only().state)
                connect(controller, controlled)
                runCurrent()
                assertContentEquals(file.content, (if (fetch) controller else controlled).store.published["big"])
                assertEquals(FileTransferState.DONE to FileTransferState.DONE, controller.only().state to controlled.only().state)
                assertTrue(connected!!.bytes in 1_900_000L..2_100_000L, "第二条连接上只传剩下的：${connected!!.bytes}")
            }
        }
    }

    /** 最后的 done 随断线丢了：重连后问一句就知道已经收完，不会再收一份。 */
    @Test
    fun aLostDoneDoesNotSendTheFileTwice() {
        for (fetch in listOf(false, true)) {
            pair { controller, controlled ->
                (if (fetch) controlled else controller).store.put("a", bytes(100))
                connected!!.dropTexts = { it is FileMessage.Done }
                if (fetch) controller.transfers.fetch(HERE, listOf("a"), THERE) else controller.transfers.send(HERE, listOf("a"), THERE)
                runCurrent()
                assertEquals(
                    setOf(FileTransferState.ACTIVE, FileTransferState.DONE),
                    setOf(controller.only().state, controlled.only().state),
                )
                connect(controller, controlled)
                runCurrent()
                assertEquals(FileTransferState.DONE to FileTransferState.DONE, controller.only().state to controlled.only().state)
                assertEquals(1, (if (fetch) controller else controlled).store.order.size)
            }
        }
    }

    /** 断线期间取消、又发了别的，还开始取一样东西：重连后都对得上。 */
    @Test
    fun whatHappensOfflineSurvivesReconnecting() =
        pair { controller, controlled ->
            connected!!.dropAfterBytes = 100_000
            controller.store.put("old", bytes(1_000_000))
            controller.store.put("new", bytes(10))
            controlled.store.put("wanted", bytes(20))
            controller.transfers.send(HERE, listOf("old"), THERE)
            runCurrent()
            controller.transfers.cancel(controller.only().id)
            controller.transfers.send(HERE, listOf("new"), THERE)
            controller.transfers.fetch(HERE, listOf("wanted"), THERE)
            runCurrent()
            assertEquals(FileTransferState.ACTIVE, controlled.rows().first().state, "对方还不知道")
            connect(controller, controlled)
            runCurrent()
            assertEquals(
                setOf("new") to setOf("wanted"),
                controlled.store.published.keys
                    .toSet() to
                    controller.store.published.keys
                        .toSet(),
            )
            assertEquals(listOf(FileTransferState.STOPPED, FileTransferState.DONE, FileTransferState.DONE), controlled.states())
            assertEquals(2, controlled.store.closed, "取消的那批的临时文件也删了")
        }

    @Test
    fun problemsStopOnlyThatBatchAndCanBeRetried() =
        pair { controller, controlled ->
            controlled.store.space = 1_000
            controller.store.put("big", bytes(2_000))
            controller.store.put("small", bytes(500))
            controller.store.put("broken", bytes(500), failAt = 0)
            controller.store.put("last", bytes(500))
            for (name in listOf("big", "small", "broken", "没有", "last")) controller.transfers.send(HERE, listOf(name), THERE)
            controller.transfers.fetch(HERE, listOf("也没有"), THERE)
            runCurrent()
            assertEquals(
                listOf(FileProblem.NO_SPACE, null, FileProblem.READ_FAILED, FileProblem.NOT_FOUND, null, FileProblem.NOT_FOUND),
                controller.rows().map { it.reason },
            )
            assertEquals(setOf("small", "last"), controlled.store.published.keys)
            controlled.store.space = 10_000
            controller.transfers.retry(controller.rows().first().id)
            runCurrent()
            assertTrue("big" in controlled.store.published && controller.rows().last().state == FileTransferState.DONE)
            controller.transfers.remove(controller.rows().last().id)
            assertEquals(5, controller.rows().size)
            controller.transfers.clearFinished()
            assertTrue(controller.rows().isEmpty())
        }

    @Test
    fun theControllerBrowsesThePeer() =
        pair { controller, controlled ->
            val names = List(FileProtocol.PAGE_ENTRIES * 2 + 1) { FileInfo("文件$it", size = it.toLong()) }
            controlled.store.listing = names
            val listing = async { controller.transfers.remote.list("/a", "b") }
            runCurrent()
            assertEquals(FolderListing("/a/b", "/a", names), listing.await())
            assertEquals(2, connected!!.texts.count { it is FileMessage.More }, "一页一页地要")
            val places = async { controller.transfers.remote.places() }
            val created = async { controller.transfers.remote.createFolder("/a", "新的") }
            runCurrent()
            assertEquals(listOf(FilePlace("home", "我", "/我")) to "新的", places.await() to created.await())
            controlled.store.listProblem = FileProblem.NO_ACCESS
            assertEquals(FileProblem.NO_ACCESS, problem { controller.transfers.remote.list("/secret") })
        }

    /** 对方的磁盘慢时，别的照样传；连接断了马上知道，不用等到超时。 */
    @Test
    fun aSlowFolderDoesNotBlockTransfers() =
        pair { controller, controlled ->
            controlled.store.listGate = CompletableDeferred()
            controller.store.put("a", bytes(10))
            val listing = async { runCatching { controller.transfers.remote.list("/慢") } }
            runCurrent()
            controller.transfers.send(HERE, listOf("a"), THERE)
            runCurrent()
            assertEquals(FileTransferState.DONE, controller.only().state)
            assertFalse(listing.isCompleted)
            connect(controller, controlled)
            runCurrent()
            assertEquals(FileProblem.INTERRUPTED, (listing.await().exceptionOrNull() as FileStoreException).problem)
        }

    /** 对方很慢时用户会接着点别的：前面的要停下，不能堆满之后一直回“正忙”。 */
    @Test
    fun movingOnStopsTheUnfinishedListing() =
        pair { controller, controlled ->
            controlled.store.listGate = CompletableDeferred()
            repeat(20) {
                val listing = launch { controller.transfers.remote.list("/慢$it") }
                runCurrent()
                listing.cancel()
                runCurrent()
            }
            assertEquals(20, controlled.store.listCanceled)
            controlled.store.listGate = null
            val listing = async { controller.transfers.remote.list("/快") }
            runCurrent()
            assertEquals("/快", listing.await().path)
        }

    /** 从相册导出、从 iCloud 下载可能要很久：取消了就停下，不再占着手机的空间；换过连接还要能从头读，所以传完才删。 */
    @Test
    fun preparedFilesAreReleasedWhenTheBatchEnds() =
        pair { controller, controlled ->
            controlled.store.put("a", bytes(500_000))
            val done = controlled.store.put("b", bytes(10))
            controlled.store.openGate = CompletableDeferred()
            controller.transfers.fetch(HERE, listOf("a"), THERE)
            runCurrent()
            controller.transfers.cancel(controller.only().id)
            runCurrent()
            assertEquals(1, controlled.store.openCanceled, "准备到一半就停下")
            controlled.store.openGate = null
            controller.transfers.fetch(HERE, listOf("b"), THERE)
            runCurrent()
            assertTrue(done.released && FileTransferState.DONE in controller.states())
        }

    /** 一次请求放不下几千个名字，分几次；对方说清删掉后去哪里，删不掉的说明原因。 */
    @Test
    fun theControllerDeletesOnThePeer() =
        pair { controller, controlled ->
            controlled.store.deletes = DeleteKind.TRASH
            val listing = async { controller.transfers.remote.list("/a") }
            runCurrent()
            assertEquals(DeleteKind.TRASH, listing.await().deletes)
            val names = List(450) { "文件$it" }
            val done = async { controller.transfers.remote.delete("/a", names) }
            runCurrent()
            done.await()
            assertEquals(names, controlled.store.deleted)
            assertEquals(3, connected!!.texts.count { it is FileMessage.Delete })
            controlled.store.listProblem = FileProblem.NO_ACCESS
            assertEquals(FileProblem.NO_ACCESS, problem { controller.transfers.remote.delete("/a", listOf("b")) })
        }

    @Test
    fun albumsTellWhatTheyAccept() =
        pair { controller, controlled ->
            controlled.store.album = true
            val listing = async { controller.transfers.remote.list("photos:/") }
            runCurrent()
            assertTrue(listing.await().run { photos && readOnly })
        }

    @Test
    fun sameNamesInOneBatchDoNotOverwriteEachOther() {
        val paths = listOf("a.txt", "A.txt", "照片/1.jpg", "照片/1.JPG", "照片", "a (1).txt", "照片/2.jpg")
        assertEquals(
            listOf("a.txt", "A (1).txt", "照片/1.jpg", "照片/1 (1).JPG", "照片 (1)", "a (1) (1).txt", "照片/2.jpg"),
            distinctPaths(paths.map { it.split('/') }).map { it.joinToString("/") },
        )
    }

    /** 不守规矩的主控端：位置跳跃、清单不合规矩、没说放哪里，都不会写到磁盘上。 */
    @Test
    fun invalidUploadsAreRefused() =
        alone(controller = false) { side, wire, replies ->
            val manifest = FileProtocol.encodeManifest(listOf(FileEntry("../../a", 50)))
            val offer = FileMessage.Offer(2, "a", 1, 1, manifest.size + 50L, manifest.size, "/x")
            wire.left.send(FileProtocol.encode(offer.copy(id = 0, bytes = 1)))
            wire.left.send(FileProtocol.encode(offer.copy(id = 4, into = null)))
            wire.left.send(FileProtocol.encode(offer))
            wire.left.send(FileProtocol.encodeChunk(2, 0, manifest))
            wire.left.send(FileProtocol.encodeChunk(2, manifest.size.toLong(), ByteArray(10)))
            wire.left.send(FileProtocol.encodeChunk(2, manifest.size + 30L, ByteArray(10)))
            runCurrent()
            assertEquals(
                listOf(FileMessage.Cancel(0, "invalid"), FileMessage.Cancel(4, "invalid"), FileMessage.Accept(2, 0)),
                replies.take(3),
            )
            assertEquals(FileMessage.Cancel(2, "invalid"), replies.last())
            assertEquals(listOf(listOf("file", "file", "a")), side.store.created)
            assertTrue(side.store.published.isEmpty() && side.store.closed == 1)
        }

    /** 主控端没有给过对方任何权限：对方不能翻看、不能取、不能硬塞，也不能拿别的东西顶替。 */
    @Test
    fun theControlledSideCannotStartAnything() =
        alone(controller = true) { side, wire, replies ->
            side.store.put("a", bytes(10))
            val manifest = FileProtocol.encodeManifest(listOf(FileEntry("木马.exe", 5)))
            val offer = FileMessage.Offer(1, "木马.exe", 1, 1, manifest.size + 5L, manifest.size, THERE)
            for (message in listOf(FileMessage.ListFolder(1, "/"), FileMessage.Fetch(3, HERE, listOf("a")), FileMessage.Places(5), offer)) {
                wire.left.send(FileProtocol.encode(message))
            }
            runCurrent()
            assertTrue(replies.isEmpty() && side.rows().isEmpty(), "$replies")

            side.transfers.fetch("/对方", listOf("照片.jpg"), THERE)
            runCurrent()
            val id = (replies.single { it is FileMessage.Fetch }).id
            wire.left.send(FileProtocol.encode(offer.copy(id = id)))
            wire.left.send(FileProtocol.encodeChunk(id, 0, manifest + ByteArray(5)))
            runCurrent()
            assertEquals(FileTransferState.STOPPED to FileProblem.INVALID, side.only().let { it.state to it.reason })
            assertTrue(side.store.created.isEmpty() && side.store.published.isEmpty())
        }

    /** 换到直连时文件消息可能先于“换过去了”到达：先留着，换好再处理。 */
    @Test
    fun messagesThatArriveBeforeTheSwitchAreKept() =
        runTest {
            val controller = Side(controller = true)
            val controlled = Side(controller = false)
            controller.transfers.start(backgroundScope)
            controlled.transfers.start(backgroundScope)
            val wire = Wire()
            controlled.attach(Wire().right, 0)
            controlled.transfers.listen(wire.right, 3)
            controller.attach(wire.left, 3)
            controller.store.put("a", bytes(1_000))
            controller.transfers.send(HERE, listOf("a"), THERE)
            runCurrent()
            assertTrue(controlled.rows().isEmpty())
            controlled.transfers.bind(wire.right, 3)
            runCurrent()
            assertEquals(FileTransferState.DONE, controller.only().state)
        }

    @Test
    fun endingTheSessionCleansUp() =
        runTest {
            val controller = Side(controller = true)
            val controlled = Side(controller = false)
            val jobs = listOf(controller, controlled).map { it.transfers.start(CoroutineScope(backgroundScope.coroutineContext + Job())) }
            val wire = Wire().also { it.dropAfterBytes = 100_000 }
            controller.attach(wire.left, 0)
            controlled.attach(wire.right, 0)
            val file = controller.store.put("a", bytes(1_000_000))
            controller.transfers.send(HERE, listOf("a"), THERE)
            controlled.store.listGate = CompletableDeferred()
            val listing = async { runCatching { controller.transfers.remote.list("/慢") } }
            runCurrent()
            jobs.forEach { it.cancel() }
            runCurrent()
            assertTrue(file.closed && controlled.store.closed == 1 && controlled.store.published.isEmpty())
            assertEquals(FileTransferState.STOPPED to FileTransferState.STOPPED, controller.only().state to controlled.only().state)
            assertTrue(listing.await().isFailure && !controller.transfers.available.value)
            assertEquals(FileProblem.INTERRUPTED, problem { controller.transfers.remote.places() })
        }

    private var connected: Wire? = null
    private var generation = 0

    private fun pair(body: suspend TestScope.(Side, Side) -> Unit) =
        runTest {
            val controller = Side(controller = true)
            val controlled = Side(controller = false)
            controller.transfers.start(backgroundScope)
            controlled.transfers.start(backgroundScope)
            connect(controller, controlled)
            runCurrent()
            body(controller, controlled)
        }

    /** 只有一端是真的，另一端由测试说话；[MutableList] 里是它的答复。 */
    private fun alone(
        controller: Boolean,
        body: suspend TestScope.(Side, Wire, MutableList<FileMessage>) -> Unit,
    ) = runTest {
        val side = Side(controller)
        side.transfers.start(backgroundScope)
        val wire = Wire()
        side.attach(wire.right, 0)
        val replies = mutableListOf<FileMessage>()
        wire.left.setListener(recorder(replies))
        runCurrent()
        body(side, wire, replies)
    }

    private fun connect(
        controller: Side,
        controlled: Side,
    ) {
        val wire = Wire()
        connected = wire
        controller.attach(wire.left, generation)
        controlled.attach(wire.right, generation)
        generation += 1
    }

    private suspend fun problem(block: suspend () -> Unit) = assertFailsWith<FileStoreException> { block() }.problem

    internal class Side(
        controller: Boolean,
    ) {
        val store = MemoryStore()
        val transfers = FileTransfers(store, controller)

        fun attach(
            channel: RtcDataChannel,
            generation: Int,
        ) {
            transfers.listen(channel, generation)
            transfers.bind(channel, generation)
            transfers.onPeerReady()
        }

        fun rows() = transfers.transfers.value

        fun states() = rows().map { it.state }

        fun only() = rows().single()
    }

    /** 一对直接相连的通道；可以在传够一定字节后断开，或丢掉某些消息。 */
    internal class Wire {
        var dropAfterBytes = Long.MAX_VALUE
        var dropTexts: (FileMessage) -> Boolean = { false }
        val texts = mutableListOf<FileMessage>()
        var bytes = 0L
        val left = End()
        val right = End()

        init {
            left.other = right
            right.other = left
        }

        inner class End : RtcDataChannel {
            lateinit var other: End
            private var listener: DataChannelListener? = null
            override val spec = DataChannelSpec.FILE
            override val bufferedAmount = 0L

            override fun send(bytes: ByteArray): Boolean {
                if (this@Wire.bytes >= dropAfterBytes) return false
                this@Wire.bytes += bytes.size
                other.listener?.onBinary(bytes)
                return true
            }

            override fun send(text: String): Boolean {
                if (this@Wire.bytes >= dropAfterBytes) return false
                val message = FileProtocol.decode(text)!!
                texts += message
                if (!dropTexts(message)) other.listener?.onText(text)
                return true
            }

            override fun setListener(listener: DataChannelListener?) {
                this.listener = listener
                listener?.onOpen()
            }

            override fun close() = Unit
        }
    }

    internal class MemoryStore : FileStore {
        /** 本机有的文件：都在 [HERE] 里。 */
        private val files = mutableListOf<MemoryFile>()
        val folders = mutableListOf<String>()

        var space = Long.MAX_VALUE
        var into: String? = null
        val created = mutableListOf<List<String>>()
        val createdFolders = mutableListOf<List<String>>()
        val published = mutableMapOf<String, ByteArray>()
        val modified = mutableMapOf<String, Long?>()
        val order = mutableListOf<String>()
        var closed = 0

        var listing = emptyList<FileInfo>()
        var listProblem: FileProblem? = null
        var listGate: CompletableDeferred<Unit>? = null
        var album = false
        var deletes: DeleteKind? = null
        val deleted = mutableListOf<String>()

        override suspend fun delete(
            path: String,
            names: List<String>,
        ) {
            listProblem?.let { throw FileStoreException(it) }
            deleted += names
        }

        /** 经剪贴板收发（ADR-044）；默认像手机那样不支持。 */
        override var clipboard: ClipboardStore? = null

        fun withClipboard() =
            apply {
                clipboard =
                    object : ClipboardStore {
                        override suspend fun open(paths: List<String>): List<OutgoingFile> {
                            openGate?.await()
                            return paths.flatMap { path -> files.filter { it.path == baseName(path) } }
                        }

                        override suspend fun receive(totalBytes: Long) = receive(STAGING, totalBytes)

                        override suspend fun measure(paths: List<String>) = open(paths).sumOf { it.size }
                    }
            }

        var openGate: CompletableDeferred<Unit>? = null
        var openCanceled = 0
        var listCanceled = 0

        fun put(
            path: String,
            content: ByteArray,
            modified: Long? = null,
            failAt: Long = Long.MAX_VALUE,
            pauseAt: Long = Long.MAX_VALUE,
        ) = MemoryFile(path, content, modified, failAt, pauseAt).also { files += it }

        override suspend fun places() = listOf(FilePlace("home", "我", "/我"))

        override suspend fun list(
            path: String,
            name: String?,
        ): FolderListing {
            try {
                listGate?.await()
            } catch (e: CancellationException) {
                listCanceled += 1
                throw e
            }
            listProblem?.let { throw FileStoreException(it) }
            return FolderListing(
                if (name ==
                    null
                ) {
                    path
                } else {
                    "$path/$name"
                },
                path,
                listing,
                photos = album,
                readOnly = album,
                deletes = deletes,
            )
        }

        override suspend fun createFolder(
            path: String,
            name: String,
        ) = name

        override suspend fun open(
            path: String,
            names: List<String>,
        ): List<OutgoingFile> {
            check(path == HERE)
            try {
                openGate?.await()
            } catch (e: CancellationException) {
                openCanceled += 1
                throw e
            }
            return names.flatMap { name ->
                files.filter { it.path == name || it.path.startsWith("$name/") } +
                    folders.filter { it == name || it.startsWith("$name/") }.map { EmptyFolder(it) }
            }
        }

        override suspend fun receive(
            into: String,
            totalBytes: Long,
        ): FileInbox {
            if (totalBytes > space) throw FileStoreException(FileProblem.NO_SPACE)
            this.into = into
            return object : FileInbox {
                private val files = mutableMapOf<List<String>, ByteArray>()

                override suspend fun create(
                    path: List<String>,
                    modified: Long?,
                ): FileSink {
                    created += path
                    files[path] = ByteArray(0)
                    this@MemoryStore.modified[path.joinToString("/")] = modified
                    val parts = mutableListOf<ByteArray>()
                    return object : FileSink {
                        override suspend fun write(bytes: ByteArray) {
                            parts += bytes
                        }

                        override suspend fun close() {
                            val whole = ByteArray(parts.sumOf { it.size })
                            parts.fold(0) { at, part -> at + part.size.also { part.copyInto(whole, at) } }
                            files[path] = whole
                        }
                    }
                }

                override suspend fun createFolder(path: List<String>) {
                    createdFolders += path
                }

                override suspend fun publish(root: String): String {
                    order += root
                    files.filterKeys { it.first() == root }.forEach { (path, data) -> published[path.joinToString("/")] = data }
                    return "$into/$root"
                }

                override suspend fun close() {
                    closed += 1
                }
            }
        }
    }

    internal class EmptyFolder(
        override val path: String,
    ) : OutgoingFile {
        override val size = 0L
        override val isFolder = true

        override suspend fun read(
            offset: Long,
            length: Int,
        ): ByteArray = error("空文件夹没有内容")

        override suspend fun close() = Unit
    }

    /** 读到 [pauseAt] 时停下来等 [gate]，读到 [failAt] 时出错。 */
    internal class MemoryFile(
        override val path: String,
        val content: ByteArray,
        override val modified: Long?,
        private val failAt: Long,
        private val pauseAt: Long,
    ) : OutgoingFile {
        override val size = content.size.toLong()
        val gate = CompletableDeferred<Unit>()
        var closed = false
        var released = false

        override suspend fun release() {
            released = true
        }

        override suspend fun read(
            offset: Long,
            length: Int,
        ): ByteArray {
            // 不是约定的异常类型，也只能停掉这一批。
            check(offset < failAt) { "磁盘被拔掉了" }
            if (offset + length > pauseAt) gate.await()
            return content.copyOfRange(offset.toInt(), offset.toInt() + length)
        }

        override suspend fun close() {
            closed = true
        }
    }

    private fun recorder(into: MutableList<FileMessage>) =
        object : DataChannelListener {
            override fun onOpen() = Unit

            override fun onBinary(bytes: ByteArray) = Unit

            override fun onText(text: String) {
                into += FileProtocol.decode(text)!!
            }

            override fun onClosed() = Unit
        }

    internal companion object {
        const val STAGING = "/缓存/剪贴板"
        const val HERE = "/这里"
        const val THERE = "/那里"

        fun bytes(size: Int): ByteArray = Random(size).nextBytes(size)
    }
}
