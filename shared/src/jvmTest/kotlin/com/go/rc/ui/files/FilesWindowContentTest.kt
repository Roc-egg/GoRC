package com.go.rc.ui.files

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.go.rc.FilesHost
import com.go.rc.FilesWindow
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.session.link.FileInbox
import com.go.rc.core.session.link.FileStore
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.core.session.link.FolderListing
import com.go.rc.core.session.link.OutgoingFile
import com.go.rc.core.session.link.RemoteFiles
import com.go.rc.ui.theme.GoRcTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** 用鼠标操作桌面的文件窗口：勾选后点按钮、拖到另一栏、进文件夹。与应用里一样，画面与协程都在 AWT 事件线程上。 */
@OptIn(ExperimentalComposeUiApi::class)
class FilesWindowContentTest {
    private val ui = Executor { SwingUtilities.invokeLater(it) }.asCoroutineDispatcher()
    private val scope = CoroutineScope(ui + SupervisorJob())
    private val fake = Fake()
    private val state = onUi { FilesState(fake, fake, scope).also { it.start() } }
    private val devices = FilesDevices("本机", DevicePlatform.MACOS, "对方", DevicePlatform.WINDOWS)
    private var time = 0L
    private val scene =
        onUi {
            ImageComposeScene(1040, 700, Density(1f), coroutineContext = ui) {
                GoRcTheme(darkTheme = false) { FilesWindowContent(state, devices, ConnectionPath.P2P) }
            }
        }

    init {
        draw()
    }

    @AfterTest
    fun close() {
        onUi { scene.close() }
        scope.cancel()
    }

    @Test
    fun checkedFilesAreSentWithTheButton() {
        click(CHECKBOX_X, SECOND_ROW)
        assertEquals(setOf("a.txt"), state.local.selected)
        click(SEND_BUTTON.x, SEND_BUTTON.y)
        assertEquals(listOf("发 /本机 [a.txt] → C:\\对方"), fake.calls)
        assertEquals(emptySet(), state.local.selected)
        click(SEND_BUTTON.x, SEND_BUTTON.y)
        assertEquals(1, fake.calls.size, "没有选中时点不了")
    }

    @Test
    fun rowsCanBeDraggedToTheOtherSide() {
        drag(Offset(200f, SECOND_ROW), Offset(700f, 400f))
        assertEquals(listOf("发 /本机 [a.txt] → C:\\对方"), fake.calls)
        // 选中的一起带过去；反方向是取回。
        click(REMOTE_X + CHECKBOX_X, FIRST_ROW)
        click(REMOTE_X + CHECKBOX_X, SECOND_ROW)
        drag(Offset(REMOTE_X + 200f, SECOND_ROW), Offset(200f, 400f))
        assertEquals("取 C:\\对方 [文件夹, a.txt] → /本机", fake.calls.last())
        // 在自己那一栏里松手什么也不做。
        drag(Offset(200f, SECOND_ROW), Offset(200f, 400f))
        assertEquals(2, fake.calls.size)
    }

    @Test
    fun clickingAFolderOpensIt() {
        click(200f, FIRST_ROW)
        assertEquals("/本机/文件夹", state.local.path)
        assertEquals("C:\\对方", state.remote.path)
    }

    private fun click(
        x: Float,
        y: Float,
    ) {
        send(PointerEventType.Move, Offset(x, y))
        send(PointerEventType.Press, Offset(x, y))
        send(PointerEventType.Release, Offset(x, y))
        draw()
    }

    private fun drag(
        from: Offset,
        to: Offset,
    ) {
        send(PointerEventType.Move, from)
        send(PointerEventType.Press, from)
        for (step in 1..10) {
            send(PointerEventType.Move, from + (to - from) * (step / 10f))
            draw()
        }
        send(PointerEventType.Release, to)
        draw()
    }

    private fun send(
        type: PointerEventType,
        at: Offset,
    ) = onUi { scene.sendPointerEvent(type, at) }

    /** 每一帧之间让事件线程先处理完排着队的事。 */
    private fun draw() =
        repeat(4) {
            onUi {
                time += 16_000_000
                scene.render(time).close()
            }
        }

    private fun <T> onUi(block: () -> T): T = FutureTask(block).also { SwingUtilities.invokeAndWait(it) }.get()

    private class Fake :
        RemoteFiles,
        FilesHost {
        val calls = mutableListOf<String>()
        override val store: FileStore = Folder("/本机", "/")
        override val remote = Folder("C:\\对方", "\\")
        override val transfers = MutableStateFlow<List<FileTransfer>>(emptyList())
        override val available = MutableStateFlow(true)
        override val window =
            object : FilesWindow {
                override val controlsWidth = 62

                @Composable
                override fun Show(
                    title: String,
                    requests: Int,
                    onClose: () -> Unit,
                    content: @Composable () -> Unit,
                ) = Unit

                @Composable
                override fun dropTarget(
                    onHover: (Boolean) -> Unit,
                    onDrop: (folder: String, names: List<String>) -> Unit,
                ): Modifier = Modifier
            }

        override fun send(
            path: String,
            names: List<String>,
            into: String,
        ) {
            calls += "发 $path $names → $into"
        }

        override fun fetch(
            path: String,
            names: List<String>,
            into: String,
        ) {
            calls += "取 $path $names → $into"
        }

        override fun pause(id: Long) = Unit

        override fun resume(id: Long) = Unit

        override fun cancel(id: Long) = Unit

        override fun retry(id: Long) = Unit

        override fun remove(id: Long) = Unit

        override fun clearFinished() = Unit
    }

    private class Folder(
        private val root: String,
        private val separator: String,
    ) : FileStore {
        override suspend fun places() = listOf(FilePlace("home", "我", root))

        override suspend fun list(
            path: String,
            name: String?,
        ) = FolderListing(
            if (name == null) path else path + separator + name,
            root,
            listOf(FileInfo("文件夹", folder = true), FileInfo("a.txt", size = 5)),
        )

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
        /** 都是 1040×700 的窗口里的位置，每行 34。 */
        const val CHECKBOX_X = 34f
        const val FIRST_ROW = 188f
        const val SECOND_ROW = 222f
        const val REMOTE_X = 512f
        val SEND_BUTTON = Offset(437f, 608f)
    }
}
