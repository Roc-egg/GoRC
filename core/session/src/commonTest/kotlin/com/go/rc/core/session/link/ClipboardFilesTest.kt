package com.go.rc.core.session.link

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.file.FileMessage
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.realtime.KeyModifiers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 复制粘贴文件（ADR-044）：两端各一个 [FileTransfers]，主控端的按键与两边的剪贴板由测试扮演。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClipboardFilesTest {
    @Test
    fun pastingUploadsFirstAndThenPressesPasteForTheUser() =
        session {
            val report = here.store.put("报告.docx", content(300_000))
            here.store.put("图.png", content(10))
            clipboard.onLocalCopy(files("/桌面/报告.docx", "/下载/图.png"))
            runCurrent()
            assertTrue(there.rows().isEmpty() && clipboard.card.value == null, "只是复制，什么也不传")

            assertTrue(pressPaste(), "这次按键不发给对方")
            runCurrent()
            assertContentEquals(report.content, there.store.published["报告.docx"])
            assertEquals(listOf(listOf("${FileTransfersTest.STAGING}/报告.docx", "${FileTransfersTest.STAGING}/图.png")), placedThere)
            assertEquals(1, pastes, "对方放好以后才按")
            val card = assertNotNull(clipboard.card.value)
            assertEquals(
                listOf<Any?>(ClipboardStage.PASTED, "报告.docx", 2, 300_010L),
                listOf(card.stage, card.name, card.items, card.totalBytes),
            )
            assertTrue(here.rows().none { it.clipboard != null }, "不留在文件窗口的列表里")

            advanceTimeBy(3_000)
            runCurrent()
            assertNull(clipboard.card.value)
            assertFalse(pressPaste(), "对方的剪贴板里已经有了，照常发过去")
        }

    @Test
    fun doingSomethingElseMeanwhileCancelsTheAutomaticPaste() =
        session {
            here.store.put("a", content(100))
            val gate = CompletableDeferred<Unit>().also { here.store.openGate = it }
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            assertEquals(ClipboardStage.SENDING, clipboard.card.value?.stage)
            clipboard.guard.onKey(CTRL, pressed = true, KeyModifiers.LEFT_CTRL) // 修饰键不算
            clipboard.guard.onOtherAction()
            gate.complete(Unit)
            runCurrent()
            assertEquals(ClipboardStage.PLACED to 0, clipboard.card.value?.stage to pastes)
            assertFalse(pressPaste(), "这次是用户自己按的")
        }

    @Test
    fun pressingPasteAgainWhileWaitingStillPastesOnce() =
        session {
            here.store.put("a", content(100))
            val gate = CompletableDeferred<Unit>().also { here.store.openGate = it }
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            clipboard.guard.onOtherAction() // 点了一下别处
            assertTrue(pressPaste(), "又在那里按了粘贴，不发过去")
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(ClipboardStage.PASTED to 1, clipboard.card.value?.stage to pastes)
        }

    @Test
    fun onlyThePlatformShortcutCounts() {
        val windows = PasteShortcut(meta = false)
        assertTrue(windows.matches(V, KeyModifiers.LEFT_CTRL) && windows.matches(V, KeyModifiers.RIGHT_CTRL))
        assertTrue(windows.matches(V, KeyModifiers.LEFT_CTRL or KeyModifiers.CAPS_LOCK or KeyModifiers.NUM_LOCK))
        assertFalse(windows.matches(V, KeyModifiers.LEFT_META) || windows.matches(V, 0) || windows.matches(V - 1, KeyModifiers.LEFT_CTRL))
        assertFalse(windows.matches(V, KeyModifiers.LEFT_CTRL or KeyModifiers.LEFT_SHIFT), "只粘贴文字的快捷键")
        val mac = PasteShortcut(meta = true)
        assertTrue(mac.matches(V, KeyModifiers.LEFT_META) && !mac.matches(V, KeyModifiers.LEFT_CTRL))
        assertEquals(KeyModifiers.LEFT_CTRL or KeyModifiers.RIGHT_META, PasteShortcut.modifiersOf(setOf(CTRL, 0xE7, V, -1)))
    }

    /** 谁后复制就粘贴谁的。 */
    @Test
    fun theLatestCopyWins() =
        session {
            here.store.put("a", content(100))
            clipboard.onLocalCopy(files("/x/a"))
            clipboard.onRemoteCopy(null) // 对方后来复制了一段文字
            runCurrent()
            assertFalse(pressPaste())
            clipboard.onLocalCopy(files("/x/a"))
            clipboard.onLocalCopy(ClipboardContent.Text("文字会同步过去"))
            runCurrent()
            assertFalse(pressPaste())
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            assertTrue(pressPaste())
        }

    @Test
    fun cancelStopsTheUploadAndLetsPasteThrough() =
        session {
            val file = here.store.put("a", content(500_000), pauseAt = 200_000)
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            val card = assertNotNull(clipboard.card.value)
            assertTrue(card.stage == ClipboardStage.SENDING && card.totalBytes == 500_000L)
            clipboard.cancel()
            file.gate.complete(Unit)
            runCurrent()
            assertNull(clipboard.card.value)
            assertTrue(there.store.published.isEmpty() && placedThere.isEmpty() && pastes == 0)
            assertTrue(here.rows().isEmpty() && there.only().state == FileTransferState.STOPPED)
            assertFalse(pressPaste(), "不想传了，就能贴对方自己的")
        }

    /** 刚复制的文字会马上同步过去，晚到的文件不能把它冲掉。 */
    @Test
    fun copyingTextMeanwhileAbandonsTheUpload() =
        session {
            val file = here.store.put("a", content(500_000), pauseAt = 200_000)
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            clipboard.onLocalCopy(ClipboardContent.Text("后来的"))
            file.gate.complete(Unit)
            runCurrent()
            assertTrue(placedThere.isEmpty() && pastes == 0 && clipboard.card.value == null)
        }

    @Test
    fun failuresExplainThemselvesAndCanBeRetried() =
        session {
            here.store.put("a", content(100))
            there.store.space = 0
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            assertEquals(ClipboardStage.FAILED to FileProblem.NO_SPACE, clipboard.card.value?.let { it.stage to it.reason })
            there.store.space = Long.MAX_VALUE
            assertTrue(pressPaste(), "再按一次就是重试")
            runCurrent()
            assertEquals(ClipboardStage.PASTED, clipboard.card.value?.stage)

            // 对方的剪贴板一直被别的程序占着：不能说已经放好了。
            canPlace = false
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            assertEquals(ClipboardStage.FAILED to 1, clipboard.card.value?.stage to pastes)
        }

    @Test
    fun remoteFilesComeOnlyWhenAsked() =
        session {
            val photo = there.store.put("照片.jpg", content(200_000))
            copiedThere = 7L to listOf("/对方/照片.jpg")
            clipboard.onRemoteCopy(ControlMessage.ClipboardFiles(7, items = 1, name = "照片.jpg", bytes = 200_000))
            runCurrent()
            assertEquals(ClipboardCard(ClipboardStage.OFFERED, "照片.jpg", 1, 200_000, incoming = true), clipboard.card.value)
            assertTrue(here.rows().isEmpty() && there.rows().isEmpty(), "没有点就不下载")
            clipboard.fetch()
            runCurrent()
            assertContentEquals(photo.content, here.store.published["照片.jpg"])
            assertEquals(listOf(listOf("${FileTransfersTest.STAGING}/照片.jpg")), placedHere)
            assertEquals(ClipboardStage.FETCHED, clipboard.card.value?.stage)
            assertEquals(0, pastes)
        }

    @Test
    fun ignoredOffersGoAwayAndNewerCopiesReplaceThem() =
        session {
            clipboard.onRemoteCopy(ControlMessage.ClipboardFiles(1, items = 3, name = "a"))
            runCurrent()
            advanceTimeBy(10_000)
            clipboard.onRemoteCopy(ControlMessage.ClipboardFiles(2, items = 1, name = "b"))
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals("b", clipboard.card.value?.name, "重新计时")
            clipboard.onRemoteCopy(ControlMessage.ClipboardFiles(3, items = 0))
            runCurrent()
            assertNull(clipboard.card.value, "对方又复制了别的")
            clipboard.onRemoteCopy(ControlMessage.ClipboardFiles(4, items = 1, name = "c"))
            runCurrent()
            advanceTimeBy(16_000)
            runCurrent()
            assertNull(clipboard.card.value)
            // 收起以后再点（点击与收起同时发生）也取不到已经不在的那一次。
            clipboard.fetch()
            runCurrent()
            assertEquals(ClipboardStage.FAILED to FileProblem.NOT_FOUND, clipboard.card.value?.let { it.stage to it.reason })
        }

    /** 正在传大文件时粘贴：先传剪贴板的，再接着传原来的。 */
    @Test
    fun clipboardGoesAheadOfOtherTransfers() =
        session {
            val big = here.store.put("大.iso", content(900_000), pauseAt = 300_000)
            here.store.put("a", content(50_000))
            here.transfers.send(FileTransfersTest.HERE, listOf("大.iso"), "/对方/资料")
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            // 读盘停着，松开以后两批都要传完。
            big.gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("a", "大.iso"), there.store.order)
            assertEquals(FileTransferState.DONE, here.only().state)
            assertEquals(1, pastes)
        }

    /** 对方没有授予剪贴板（或是手机）：说要放进剪贴板也不收，取也不给。 */
    @Test
    fun withoutPermissionNothingGoesThroughTheClipboard() =
        session(clipboardThere = false) {
            here.store.put("a", content(100))
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            pressPaste()
            runCurrent()
            assertTrue(there.store.published.isEmpty() && there.rows().isEmpty())
            assertEquals(ClipboardStage.FAILED, clipboard.card.value?.stage)
        }

    @Test
    fun nothingIsHeldBackUntilThePeerSaysItSupportsThis() =
        session(ready = false) {
            clipboard.onLocalCopy(files("/x/a"))
            runCurrent()
            assertFalse(pressPaste(), "旧版本：照常发过去")
        }

    // ---- 台架 ----

    private class Bench(
        val scope: TestScope,
        val clipboard: ClipboardFiles,
        val here: FileTransfersTest.Side,
        val there: FileTransfersTest.Side,
    ) {
        var pastes = 0
        var canPlace = true
        var copiedThere: Pair<Long, List<String>>? = null
        val placedHere = mutableListOf<List<String>>()
        val placedThere = mutableListOf<List<String>>()

        fun runCurrent() = scope.runCurrent()

        fun advanceTimeBy(millis: Long) = scope.advanceTimeBy(millis)

        /** 按下再松开对方系统（Windows）的粘贴快捷键；返回有没有被拦下。 */
        fun pressPaste(): Boolean {
            clipboard.guard.onKey(CTRL, pressed = true, KeyModifiers.LEFT_CTRL)
            val held = clipboard.guard.onKey(V, pressed = true, KeyModifiers.LEFT_CTRL)
            assertEquals(held, clipboard.guard.onKey(V, pressed = false, KeyModifiers.LEFT_CTRL), "按下与抬起要么都发、要么都不发")
            clipboard.guard.onKey(CTRL, pressed = false, 0)
            return held
        }

        fun link(
            placed: MutableList<List<String>>,
            copied: () -> Pair<Long, List<String>>?,
        ) = object : ClipboardLink {
            override suspend fun place(paths: List<String>) = canPlace.also { if (it) placed += paths }

            override fun copied(copy: Long) = copied()?.takeIf { it.first == copy }?.second
        }
    }

    private fun session(
        clipboardThere: Boolean = true,
        ready: Boolean = true,
        body: suspend Bench.() -> Unit,
    ) = runTest {
        val here = FileTransfersTest.Side(controller = true).also { it.store.withClipboard() }
        val there = FileTransfersTest.Side(controller = false).also { it.store.withClipboard() }
        lateinit var bench: Bench
        val clipboard = ClipboardFiles(here.transfers, { true.also { bench.pastes += 1 } }, DevicePlatform.WINDOWS)
        bench = Bench(this, clipboard, here, there)
        here.transfers.clipboard = bench.link(bench.placedHere) { null }
        if (clipboardThere) there.transfers.clipboard = bench.link(bench.placedThere) { bench.copiedThere }
        here.transfers.start(backgroundScope)
        there.transfers.start(backgroundScope)
        val wire = FileTransfersTest.Wire()
        here.attach(wire.left, 0)
        there.attach(wire.right, 0)
        backgroundScope.launch { clipboard.run() }
        if (ready) clipboard.onPeerReady()
        runCurrent()
        bench.body()
        assertTrue(wire.texts.none { it is FileMessage.Offer && it.clipboard && it.into != null })
    }

    private fun files(vararg paths: String) = ClipboardContent.Files(paths.toList())

    private fun content(size: Int) = ByteArray(size) { (it * 31 + size).toByte() }

    private companion object {
        const val V = 0x19
        const val CTRL = 0xE0
    }
}
