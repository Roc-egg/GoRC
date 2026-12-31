package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.chunked.AuxCodec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 剪贴板同步（docs/03 §9.4、ADR-043）：两端各一个 [ClipboardSync]，中间的线路由测试一块一块地送。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClipboardSyncTest {
    @Test
    fun imagesArriveIntactAndNeverFloodTheLink() {
        val line = Line()
        val image = image(3_000_000)
        line.a.sync.onPeer(acceptsImages = true, line.a.aux)
        line.b.sync.onPeer(acceptsImages = true, line.b.aux)
        line.a.copy(image)
        // 对方还没有确认时，在途的不超过窗口（最多多出一块）。
        assertTrue(line.a.out.sumOf { it.size } <= FileWindow.START + AuxCodec.MAX_CHUNK_DATA * 2, "一次塞进去 ${line.a.out.sumOf { it.size }}")
        assertFalse(line.a.sync.idle)
        line.deliverAll()
        assertContentEquals(image.bytes, assertIs<ClipboardContent.Image>(line.b.arrived.single()).bytes)
        assertTrue(line.a.sync.idle && line.a.aux.idle && line.b.aux.idle)
    }

    @Test
    fun cursorShapesSlipInBetweenTheChunks() {
        val line = Line().ready()
        val image = image(600_000)
        line.b.copy(image)
        line.deliver(from = line.b, chunks = 3)
        val shape = ByteArray(40_000) { it.toByte() }
        // 编号特意与图片的相同：两者互不相干。
        assertTrue(line.b.aux.send(AuxKind.CURSOR_SHAPE, shape, transferId = 0))
        line.deliverAll()
        assertContentEquals(
            shape,
            line.a.shapes
                .single()
                .data,
        )
        assertContentEquals(image.bytes, assertIs<ClipboardContent.Image>(line.a.arrived.single()).bytes)
    }

    @Test
    fun aNewerCopyReplacesTheOneStillBeingSent() {
        val line = Line().ready()
        line.a.copy(image(2_000_000))
        line.deliver(from = line.a, chunks = 4)
        line.a.copy(ClipboardContent.Text("后来复制的"))
        line.deliverAll()
        assertEquals(listOf<ClipboardContent>(ClipboardContent.Text("后来复制的")), line.b.arrived)
        assertTrue(line.a.sync.idle && line.b.aux.idle, "没收完的图片不能一直占着，否则换不到直连")
    }

    @Test
    fun oldVersionsOnlyGetTextInOneRun() {
        val line = Line()
        line.a.copy(image(50_000))
        assertTrue(line.a.out.isEmpty(), "对方说明能力之前不发")
        line.a.sync.onPeer(acceptsImages = false, line.a.aux)
        assertTrue(line.a.out.isEmpty() && line.a.sync.idle, "图片不发给不认识它的旧版本")
        line.a.copy(ClipboardContent.Text("长".repeat(200_000)))
        // 旧版本不会确认，也不能等确认。
        assertEquals(600_000, line.a.out.sumOf { it.size - AuxCodec.HEADER_SIZE })
        assertTrue(line.a.sync.idle)
    }

    @Test
    fun unfinishedContentStartsOverOnANewConnection() {
        val line = Line().ready()
        val image = image(1_000_000)
        line.a.copy(image)
        line.deliver(from = line.a, chunks = 5)
        line.reconnect()
        assertTrue(line.a.out.isEmpty(), "新连接上先等对方说明能力")
        line.ready().deliverAll()
        assertContentEquals(image.bytes, assertIs<ClipboardContent.Image>(line.b.arrived.single()).bytes)
        // 发完的不再重发。
        line.reconnect()
        line.ready().deliverAll()
        assertEquals(1, line.b.arrived.size)
    }

    @Test
    fun emptyTextIsStillAnObject() {
        val line = Line().ready()
        line.a.copy(ClipboardContent.Text(""))
        line.deliverAll()
        assertEquals(listOf<ClipboardContent>(ClipboardContent.Text("")), line.b.arrived)
        assertTrue(line.a.sync.idle)
    }

    @Test
    fun unreadableOrHugePicturesAreDropped() {
        assertNull(ClipboardContent.ofImage("GIF89a 不支持".encodeToByteArray()))
        assertNull(ClipboardContent.ofImage(png(100, 100, 40).copyOf(20)), "文件头不全")
        assertNull(ClipboardContent.ofImage(png(0, 100, 40)))
        assertNull(ClipboardContent.ofImage(png(60_000, 60_000, 200)), "很小的文件，解出来有 36 亿像素")
        assertNull(ClipboardContent.ofImage(png(100, 100, ClipboardContent.MAX_IMAGE_BYTES + 1)))
        val line = Line().ready()
        line.a.aux.send(AuxKind.CLIPBOARD_IMAGE, png(60_000, 60_000, 200))
        line.deliverAll()
        assertTrue(line.b.arrived.isEmpty())
    }

    @Test
    fun jpegSizeIsReadFromTheFrameHeader() {
        val start = bytes(0xFF, 0xD8)
        val exif = bytes(0xFF, 0xE1, 0x00, 0x06, 1, 2, 3, 4)
        val huffman = bytes(0xFF, 0xC4, 0x00, 0x04, 0, 0) // 与帧头同一段编号，但不是帧头
        val frame = bytes(0xFF, 0xC2, 0x00, 0x11, 8, 0x04, 0x38, 0x07, 0x80, 3, 0, 0, 0, 0)
        val header = assertNotNull(ImageHeader.of(start + exif + huffman + frame))
        assertEquals(Triple(ImageFormat.JPEG, 1920, 1080), Triple(header.format, header.width, header.height))
        assertNull(ImageHeader.of(start + exif + bytes(0xFF, 0xDA, 0, 2) + frame), "图像数据之前没有帧头")
        assertNull(ImageHeader.of(start + bytes(0xFF, 0xE1, 0, 0) + frame), "长度不对的段会原地打转")
    }

    // ---- 盯着本机剪贴板 ----

    @Test
    fun onlyNewCopiesAreReportedAndRemoteOnesDoNotBounce() =
        watching(FakeClipboard(ClipboardContent.Text("会话前复制的"))) { clipboard, sync, copied ->
            pass()
            assertTrue(copied.isEmpty() && clipboard.reads == 1, "没有变化就不读")
            clipboard.copy(ClipboardContent.Text("新的"))
            pass()
            assertEquals(listOf<ClipboardContent?>(ClipboardContent.Text("新的")), copied)

            val picture = image(500)
            sync.onRemote(AuxObject(AuxKind.CLIPBOARD_IMAGE.code, 1, picture.bytes))
            runCurrent()
            assertEquals<ClipboardContent?>(picture, clipboard.current, "马上写进本机，不等下一次轮询")
            pass()
            assertEquals(1, copied.size, "对方的图片不弹回去")

            // 别的程序把同样的内容又放了一遍（剪贴板管理器常这样做）。
            clipboard.copy(image(500))
            pass()
            assertEquals(1, copied.size)
        }

    @Test
    fun phonesAreNotAskedForWhatWasCopiedBefore() =
        watching(FakeClipboard(ClipboardContent.Text("会话前复制的"), prompts = true)) { clipboard, _, copied ->
            pass()
            assertTrue(clipboard.reads == 0 && copied.isEmpty(), "读一次系统就提示一次")
            clipboard.copy(ClipboardContent.Text("新的"))
            pass()
            assertEquals(1, clipboard.reads)
            assertEquals(listOf<ClipboardContent?>(ClipboardContent.Text("新的")), copied)
        }

    @Test
    fun busyClipboardIsTriedAgainButNotForever() =
        watching(FakeClipboard(null)) { clipboard, _, copied ->
            clipboard.copy(ClipboardContent.Text("被占用"))
            clipboard.busy = 2
            pass()
            assertEquals(listOf<ClipboardContent?>(ClipboardContent.Text("被占用")), copied)
            // 没有能同步的内容（比如复制了一段音频）：试几次就算了。
            clipboard.copy(null)
            pass()
            val reads = clipboard.reads
            pass()
            assertEquals(reads, clipboard.reads)
            assertEquals(listOf(ClipboardContent.Text("被占用"), null), copied, "主控端要知道对方的剪贴板已经换了内容")
        }

    @Test
    fun placedFilesAreConfirmedAndNotReportedAsCopies() =
        watching(FakeClipboard(null)) { clipboard, sync, copied ->
            val files = ClipboardContent.Files(listOf("/缓存/a"))
            clipboard.busy = 3
            val placed = async { sync.place(files) }
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(placed.await(), "被占用时多试几次")
            assertEquals<ClipboardContent?>(files, clipboard.current)
            clipboard.busy = 100
            val failed = async { sync.place(ClipboardContent.Files(listOf("/缓存/b"))) }
            advanceTimeBy(1_000)
            assertFalse(failed.await(), "一直写不进去就如实说")
            clipboard.busy = 0
            pass()
            assertTrue(copied.isEmpty())
        }

    @Test
    fun writeOnlyClipboardsStillReceive() =
        watching(FakeClipboard(null, readable = false)) { clipboard, sync, copied ->
            pass()
            sync.onRemote(AuxObject(AuxKind.CLIPBOARD_TEXT.code, 1, "对方的".encodeToByteArray()))
            runCurrent()
            assertEquals<ClipboardContent?>(ClipboardContent.Text("对方的"), clipboard.current)
            assertTrue(clipboard.reads == 0 && copied.isEmpty())
        }

    /** 过两秒：足够轮询几遍。 */
    private fun TestScope.pass() {
        advanceTimeBy(2_000)
        runCurrent()
    }

    private fun watching(
        clipboard: FakeClipboard,
        body: suspend TestScope.(FakeClipboard, ClipboardSync, List<ClipboardContent?>) -> Unit,
    ) = runTest {
        val copied = mutableListOf<ClipboardContent?>()
        val sync = ClipboardSync(clipboard, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { sync.watch({ true }) { copied += it } }
        runCurrent()
        body(clipboard, sync, copied)
        job.cancel()
    }

    private class FakeClipboard(
        var current: ClipboardContent?,
        private val prompts: Boolean = false,
        private val readable: Boolean = true,
    ) : ClipboardAccess {
        private var changes = 5L
        var reads = 0
        var busy = 0

        override val canRead get() = readable
        override val readingPrompts get() = prompts
        override val acceptsImages get() = true

        override fun changeCount() = changes

        override fun readText(): String? = error("会话只用 read()")

        override fun writeText(text: String) = error("会话只用 write()")

        override fun read(): ClipboardContent? {
            reads += 1
            if (busy > 0) return null.also { busy -= 1 }
            return current
        }

        override fun write(content: ClipboardContent): Boolean {
            if (busy > 0) return false.also { busy -= 1 }
            copy(content)
            return true
        }

        fun copy(content: ClipboardContent?) {
            current = content
            changes += 1
        }
    }

    // ---- 两端之间的线路 ----

    private inner class Line {
        var now = 0L
        val a = End()
        val b = End()

        inner class End {
            val out = ArrayDeque<ByteArray>()
            val arrived = mutableListOf<ClipboardContent>()
            val shapes = mutableListOf<AuxObject>()
            private val clipboard =
                object : ClipboardAccess {
                    override val acceptsImages = true

                    override fun readText(): String? = null

                    override fun writeText(text: String) = Unit
                }
            val sync = ClipboardSync(clipboard, { now })
            var aux = AuxLink(channel())

            fun channel() =
                object : RtcDataChannel {
                    override val spec = DataChannelSpec.AUX
                    override val bufferedAmount = 0L

                    override fun send(bytes: ByteArray) = out.add(bytes)

                    override fun send(text: String) = false

                    override fun setListener(listener: DataChannelListener?) = Unit

                    override fun close() = Unit
                }

            fun copy(content: ClipboardContent) = sync.onLocal(content, aux)

            fun accept(bytes: ByteArray) {
                val obj = aux.accept(bytes) ?: return
                when (obj.kind) {
                    AuxKind.CURSOR_SHAPE.code -> {
                        shapes += obj
                    }

                    AuxKind.CLIPBOARD_RECEIVED.code -> {
                        sync.onReceipt(obj.data, aux)
                    }

                    // 写进本机由 watch 负责，这里只看拼出来的对不对。
                    AuxKind.CLIPBOARD_TEXT.code -> {
                        arrived += ClipboardContent.Text(obj.data.decodeToString())
                    }

                    else -> {
                        ClipboardContent.ofImage(obj.data)?.let { arrived += it }
                    }
                }
            }
        }

        fun ready() =
            apply {
                a.sync.onPeer(acceptsImages = true, a.aux)
                b.sync.onPeer(acceptsImages = true, b.aux)
            }

        fun reconnect() {
            for (end in listOf(a, b)) {
                end.out.clear()
                end.aux = AuxLink(end.channel())
                end.sync.bind()
            }
        }

        fun deliver(
            from: End,
            chunks: Int,
        ) = repeat(chunks) {
            now += 5_000
            (if (from === a) b else a).accept(from.out.removeFirst())
        }

        fun deliverAll() {
            while (a.out.isNotEmpty() || b.out.isNotEmpty()) {
                if (a.out.isNotEmpty()) deliver(a, 1)
                if (b.out.isNotEmpty()) deliver(b, 1)
            }
        }
    }

    private fun image(size: Int) = assertNotNull(ClipboardContent.ofImage(png(1920, 1080, size)))

    /** 只有文件头是真的，其余是噪点。 */
    private fun png(
        width: Int,
        height: Int,
        size: Int,
    ): ByteArray {
        val head = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52) + int(width) + int(height)
        return head + Random(size).nextBytes(size - head.size)
    }

    private fun int(value: Int) = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
