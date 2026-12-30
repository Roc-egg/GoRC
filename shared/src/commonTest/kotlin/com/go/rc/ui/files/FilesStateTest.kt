package com.go.rc.ui.files

import com.go.rc.FilesHost
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileInbox
import com.go.rc.core.session.link.FileStore
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.core.session.link.FileTransferState
import com.go.rc.core.session.link.FolderListing
import com.go.rc.core.session.link.OutgoingFile
import com.go.rc.core.session.link.RemoteFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FilesStateTest {
    @Test
    fun opensDownloadsAndWalksAround() =
        files { state, fake ->
            state.start()
            runCurrent()
            val pane = state.remote
            assertEquals("/我/下载", pane.path)
            assertFalse(pane.canGoBack)
            pane.toggle("a.txt")
            pane.enter("照片")
            runCurrent()
            assertEquals("/我/下载/照片" to emptySet(), pane.path to pane.selected)
            pane.up()
            runCurrent()
            pane.up()
            runCurrent()
            assertEquals("/我", pane.path)
            pane.back()
            runCurrent()
            assertEquals("/我/下载", pane.path)
            pane.back()
            runCurrent()
            pane.back()
            runCurrent()
            assertEquals("/我/下载" to false, pane.path to pane.canGoBack)
            // 关掉再打开还在原处，不重新读。
            val reads = fake.remote.reads
            state.start()
            runCurrent()
            assertEquals(reads, fake.remote.reads)
        }

    /** 对方的磁盘慢时连点几下：以最后一次为准，先点的后到也不会把界面带回去。 */
    @Test
    fun onlyTheLastNavigationCounts() =
        files { state, fake ->
            state.start()
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            fake.remote.gates["/我/下载/照片"] = gate
            state.remote.enter("照片")
            runCurrent()
            assertTrue(state.remote.loading)
            state.remote.open("/我")
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals("/我" to false, state.remote.path to state.remote.loading)
        }

    @Test
    fun problemsKeepTheOldFolderAndCanBeRetried() =
        files { state, fake ->
            state.start()
            runCurrent()
            fake.remote.problems["/我/下载/照片"] = FileProblem.INTERRUPTED
            state.remote.enter("照片")
            runCurrent()
            assertEquals(FileProblem.INTERRUPTED to "/我/下载", state.remote.problem to state.remote.path)
            fake.remote.problems.clear()
            // 重新连上后自己再试，去的是刚才没去成的地方。
            state.onConnected()
            runCurrent()
            assertNull(state.remote.problem)
            assertEquals("/我/下载/照片", state.remote.path)
        }

    @Test
    fun rowsAreSortedAndHiddenOnesStayOutOfTheSelection() =
        files { state, fake ->
            fake.remote.folders["/我/下载"] =
                listOf(
                    FileInfo("第10集.mp4", size = 5, modified = 3),
                    FileInfo("第2集.mp4", size = 9, modified = 1),
                    FileInfo("b", folder = true, modified = 2),
                    FileInfo(".密", size = 1, modified = 9, hidden = true),
                    FileInfo("A.txt", size = 7, modified = 2),
                )
            state.start()
            runCurrent()
            val pane = state.remote
            assertEquals(listOf("b", "A.txt", "第2集.mp4", "第10集.mp4"), pane.rows.map { it.name })
            pane.sort = pane.sort.toggled(FileColumn.SIZE)
            assertEquals(listOf("b", "第2集.mp4", "A.txt", "第10集.mp4"), pane.rows.map { it.name })
            pane.toggleHidden()
            pane.toggleAll()
            assertTrue(".密" in pane.selected && pane.allSelected)
            assertNull(pane.selectedBytes, "选了文件夹就不知道总大小")
            pane.toggleHidden()
            assertFalse(".密" in pane.selected, "看不见的不能还选着")
            pane.toggle("b")
            assertEquals(21, pane.selectedBytes)
        }

    @Test
    fun selectedItemsGoToTheOtherSideAndTheListFollows() =
        files { state, fake ->
            state.start()
            runCurrent()
            state.local.toggle("a.txt")
            state.sendSelected()
            assertEquals(listOf("发 /我/下载 [a.txt] /我/下载"), fake.calls)
            assertTrue(state.local.selected.isEmpty())
            state.remote.toggle("a.txt")
            state.fetchSelected()
            assertEquals("取 /我/下载 [a.txt] /我/下载", fake.calls.last())

            val before = fake.remote.reads to fake.local.reads
            val sent = FileTransfer(0, incoming = false, "a.txt", 1, "/我/下载", state = FileTransferState.DONE)
            fake.transfers.value = listOf(sent, sent.copy(id = 2, into = "/别处"), sent.copy(id = 4, state = FileTransferState.STOPPED))
            runCurrent()
            assertEquals(before.first + 1 to before.second, fake.remote.reads to fake.local.reads, "只刷新显示着目标文件夹的一栏，一次")
        }

    /** Android 要先允许访问文件：没允许之前不去读本机，允许后自动打开。 */
    @Test
    fun theLocalSideWaitsForPermission() =
        files { state, fake ->
            fake.granted.value = false
            state.start()
            runCurrent()
            assertNull(state.local.path)
            assertEquals("/我/下载", state.remote.path)
            fake.granted.value = true
            runCurrent()
            assertEquals("/我/下载", state.local.path)
        }

    /** 两边都还没有允许：本机允许后就打开，不等对方那一栏。 */
    @Test
    fun theLocalSideOpensEvenIfTheOtherSideCannot() =
        files { state, fake ->
            fake.granted.value = false
            fake.remote.problems["/我/下载"] = FileProblem.NO_ACCESS
            state.start()
            runCurrent()
            assertEquals(FileProblem.NO_ACCESS, state.remote.problem)
            fake.granted.value = true
            runCurrent()
            assertEquals("/我/下载", state.local.path)
        }

    /** 相册里新的在前，不能新建文件夹；放不进去的地方，按钮、拖动都不起作用。 */
    @Test
    fun albumsShowTheNewestFirstAndMayRefuseFiles() =
        files { state, fake ->
            fake.remote.album = "/我/下载/照片"
            fake.remote.folders["/我/下载/照片"] = listOf(FileInfo("a.jpg", modified = 1), FileInfo("b.jpg", modified = 2))
            state.start()
            runCurrent()
            val pane = state.remote
            assertTrue(pane.canReceive && pane.canCreateFolder)
            pane.enter("照片")
            runCurrent()
            assertEquals(listOf("b.jpg", "a.jpg"), pane.rows.map { it.name })
            assertFalse(pane.canReceive || pane.canCreateFolder)
            pane.toggle("a.jpg")
            assertNull(pane.selectedBytes, "系统没说大小")
            state.local.toggle("a.txt")
            state.sendSelected()
            state.send("/我", listOf("b"))
            assertTrue(fake.calls.isEmpty() && state.local.selected.isNotEmpty())
            state.fetchSelected()
            assertEquals("取 /我/下载/照片 [a.jpg] /我/下载", fake.calls.single())
            pane.sort = pane.sort.toggled(FileColumn.NAME)
            assertEquals(listOf("a.jpg", "b.jpg"), pane.rows.map { it.name }, "自己选过的算数")
        }

    /** 删的是问过的那几项；没删掉时窗口留着说明原因，删掉后列表更新。 */
    @Test
    fun deletingAsksFirst() =
        files { state, fake ->
            state.start()
            runCurrent()
            val pane = state.remote
            assertNull(pane.deletes)
            pane.toggle("a.txt")
            pane.askToDelete()
            assertNull(pane.deletion, "对方不支持删除")
            fake.remote.deletes = DeleteKind.TRASH
            pane.refresh()
            runCurrent()
            pane.askToDelete()
            assertEquals(Deletion(listOf("a.txt"), hasFolders = false, DeleteKind.TRASH), pane.deletion)
            assertEquals(2, pane.rows.size, "还没有确认")
            pane.toggle("照片")
            fake.remote.problems["删除"] = FileProblem.NO_ACCESS
            pane.confirmDeletion()
            runCurrent()
            assertEquals(FileProblem.NO_ACCESS, pane.deletion?.problem)
            fake.remote.problems.clear()
            pane.confirmDeletion()
            pane.dismissDeletion()
            assertEquals(true, pane.deletion?.running, "正在删时关不掉")
            runCurrent()
            assertNull(pane.deletion)
            assertEquals(listOf("照片"), pane.rows.map { it.name })
        }

    /** iPhone 作主控端：在系统窗口里允许后，本机的相册自己打开。 */
    @Test
    fun theAlbumOpensOnceAllowed() =
        files { state, fake ->
            fake.photosBlocked.value = true
            fake.local.problems["/我/下载/照片"] = FileProblem.NO_ACCESS
            state.start()
            runCurrent()
            state.local.enter("照片")
            runCurrent()
            assertEquals(FileProblem.NO_ACCESS, state.local.problem)
            fake.local.problems.clear()
            fake.photosBlocked.value = false
            runCurrent()
            assertEquals(null to "/我/下载/照片", state.local.problem to state.local.path)
        }

    @Test
    fun namesAndSizesReadWell() {
        assertEquals(listOf("0 B", "1 KB", "1.5 KB", "99.9 KB", "684 KB", "1 MB", "1.2 GB"), SIZES.map(::formatBytes))
        assertEquals(listOf("资料", "Downloads", "D:", "/"), listOf("D:\\工作\\资料", "/Users/a/Downloads/", "D:\\", "/").map(::folderName))
        assertEquals("合同gpj.exe", visibleName("合同\u202Egpj.exe"))
        assertEquals(FileKind.APP, FileKind.of("合同\u202Egpj.EXE", folder = false))
        assertTrue(compareNames("a2", "a10") < 0 && compareNames("B", "a") > 0 && compareNames("a", "a") == 0)
        assertTrue(compareNames("a", "ab") < 0 && compareNames("a01", "a1") != 0)
    }

    private fun files(body: suspend TestScope.(FilesState, Fake) -> Unit) =
        runTest {
            val fake = Fake()
            val state = FilesState(fake, fake, backgroundScope)
            runCurrent()
            body(state, fake)
        }

    private class Fake :
        RemoteFiles,
        FilesHost {
        val local = MemoryBrowser()
        override val remote = MemoryBrowser()
        override val store: FileStore = local
        override val granted = MutableStateFlow(true)
        override val photosBlocked = MutableStateFlow(false)
        override val transfers = MutableStateFlow<List<FileTransfer>>(emptyList())
        override val available = MutableStateFlow(true)
        val calls = mutableListOf<String>()

        override fun send(
            path: String,
            names: List<String>,
            into: String,
        ) {
            calls += "发 $path $names $into"
        }

        override fun fetch(
            path: String,
            names: List<String>,
            into: String,
        ) {
            calls += "取 $path $names $into"
        }

        override fun pause(id: Long) = Unit

        override fun resume(id: Long) = Unit

        override fun cancel(id: Long) = Unit

        override fun retry(id: Long) = Unit

        override fun remove(id: Long) = Unit

        override fun clearFinished() = Unit
    }

    private class MemoryBrowser : FileStore {
        var reads = 0
        var album: String? = null
        var deletes: DeleteKind? = null

        override suspend fun delete(
            path: String,
            names: List<String>,
        ) {
            problems["删除"]?.let { throw FileStoreException(it) }
            folders[path] = folders.getValue(path).filter { it.name !in names }
        }

        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val problems = mutableMapOf<String, FileProblem>()
        val folders =
            mutableMapOf(
                "/我" to listOf(FileInfo("下载", folder = true)),
                "/我/下载" to listOf(FileInfo("照片", folder = true), FileInfo("a.txt", size = 5)),
                "/我/下载/照片" to emptyList(),
            )

        override suspend fun places() = listOf(FilePlace("home", "我", "/我"), FilePlace("downloads", "下载", "/我/下载"))

        override suspend fun list(
            path: String,
            name: String?,
        ): FolderListing {
            reads += 1
            val full = if (name == null) path else "$path/$name"
            gates[full]?.await()
            problems[full]?.let { throw FileStoreException(it) }
            val entries = folders[full] ?: throw FileStoreException(FileProblem.NOT_FOUND)
            return FolderListing(
                full,
                full.substringBeforeLast('/').ifEmpty { null },
                entries,
                photos = full == album,
                readOnly = full == album,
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
        ): List<OutgoingFile> = error("界面不直接读文件")

        override suspend fun receive(
            into: String,
            totalBytes: Long,
        ): FileInbox = error("界面不直接写文件")
    }

    private companion object {
        val SIZES = listOf(0L, 1024, 1536, 102_300, 700_416, 1_048_576, 1_288_490_189)
    }
}
