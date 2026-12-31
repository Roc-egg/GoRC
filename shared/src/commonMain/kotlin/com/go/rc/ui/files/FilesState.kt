package com.go.rc.ui.files

import androidx.compose.runtime.Stable
import com.go.rc.FilesHost
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.core.session.link.FileTransferState
import com.go.rc.core.session.link.RemoteFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 一次会话的文件传输界面：两栏与正在传的（ADR-041）。窗口关掉再打开时还在原来的位置。 */
@Stable
internal class FilesState(
    val transfers: RemoteFiles,
    val host: FilesHost,
    private val scope: CoroutineScope,
) {
    val local = FilePaneState(host.store, scope)
    val remote = FilePaneState(transfers.remote, scope)
    private val finished = mutableSetOf<Long>()
    private var started = false

    /** 第一次打开界面时调用；之前不去碰双方的磁盘，免得 macOS 无缘无故弹出授权。 */
    fun start() {
        started = true
        if (host.granted.value) local.start()
        remote.start()
    }

    init {
        // 打开过界面就算数，不看对方那一栏读没读出来：对方也没有允许时，本机这一栏照样要出来。
        scope.launch { host.granted.collect { if (it && started) local.start() } }
        scope.launch { host.photosBlocked.collect { if (!it && local.problem == FileProblem.NO_ACCESS) local.refresh() } }
        // 传完一批，显示着那个文件夹的一栏跟着更新。
        scope.launch { transfers.transfers.collect(::onTransfers) }
    }

    private fun onTransfers(rows: List<FileTransfer>) {
        for (row in rows) {
            if (row.clipboard != null || row.state != FileTransferState.DONE || !finished.add(row.id)) continue
            val pane = if (row.incoming) local else remote
            if (pane.path == row.into) pane.refresh()
        }
    }

    /** 重新连上后，断线时没打开的那一栏自己再试。 */
    fun onConnected() {
        if (remote.problem == FileProblem.INTERRUPTED) remote.refresh()
    }

    fun sendSelected() {
        if (!remote.canReceive) return
        send(local.path ?: return, local.selected.toList())
        local.clearSelection()
    }

    /** 把本机 [folder] 里的 [names] 发到对方现在打开的文件夹。 */
    fun send(
        folder: String,
        names: List<String>,
    ) {
        if (remote.canReceive) transfers.send(folder, names, remote.path ?: return)
    }

    fun fetchSelected() {
        if (!local.canReceive) return
        fetch(remote.selected.toList())
        remote.clearSelection()
    }

    /** 把对方现在打开的文件夹里的 [names] 取回到本机现在打开的文件夹。 */
    fun fetch(names: List<String>) {
        if (local.canReceive) transfers.fetch(remote.path ?: return, names, local.path ?: return)
    }

    /** 从系统的文件选择器加文件进来（iOS、鸿蒙）。 */
    fun import() {
        val folder = local.path ?: return
        val importer = host.importer ?: return
        scope.launch { if (importer.importInto(folder)) local.refresh() }
    }
}

/** 文件窗口里列出来的：经剪贴板传的有自己的卡片（ADR-044），不在这里重复。 */
internal fun List<FileTransfer>.listed(): List<FileTransfer> = filter { it.clipboard == null }

/** 正在传的里面排在最前的一批；没有就是还没结束的第一批。工具栏与手机页面上的一行进度用它。 */
internal fun List<FileTransfer>.current(): FileTransfer? =
    firstOrNull { it.state == FileTransferState.ACTIVE } ?: firstOrNull { !it.finished }
