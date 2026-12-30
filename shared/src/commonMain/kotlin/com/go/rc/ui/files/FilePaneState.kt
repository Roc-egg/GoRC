package com.go.rc.ui.files

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.session.link.FileBrowser
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.FolderListing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class FileColumn { NAME, MODIFIED, SIZE }

/** 一次删除：[problem] 为上一次没有删掉的原因。 */
internal data class Deletion(
    val names: List<String>,
    val hasFolders: Boolean,
    val kind: DeleteKind,
    val running: Boolean = false,
    val problem: FileProblem? = null,
)

internal data class FileSort(
    val column: FileColumn = FileColumn.NAME,
    val descending: Boolean = false,
) {
    /** 点同一列换方向；换到时间、大小时先看最新的、最大的。 */
    fun toggled(next: FileColumn) =
        if (next == column) copy(descending = !descending) else FileSort(next, descending = next != FileColumn.NAME)
}

/**
 * 一栏文件列表：在哪个文件夹、选中了什么、怎么排。本机与对方用同一套，区别只在 [browser]。
 * 状态都在界面线程上读写，[browser] 自己换线程。
 */
@Stable
internal class FilePaneState(
    private val browser: FileBrowser,
    private val scope: CoroutineScope,
) {
    var places by mutableStateOf<List<FilePlace>>(emptyList())
        private set
    var listing by mutableStateOf<FolderListing?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var problem by mutableStateOf<FileProblem?>(null)
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set

    private var chosenSort by mutableStateOf<FileSort?>(null)

    /** 没有选过时按名称；相册里新的在前，照片的名字看不出什么。 */
    var sort: FileSort
        get() = chosenSort ?: if (listing?.photos == true) FileSort(FileColumn.MODIFIED, descending = true) else FileSort()
        set(value) {
            chosenSort = value
        }

    var showHidden by mutableStateOf(false)
        private set

    private val history = mutableStateListOf<String>()
    private var job: Job? = null

    /** 上一次想去的地方；没去成时“重试”再去一次。 */
    private var target: Pair<String, String?>? = null

    val path: String? get() = listing?.path
    val canGoBack: Boolean get() = history.isNotEmpty()
    val canGoUp: Boolean get() = listing?.parent != null

    /** 能往这里放东西。 */
    val canReceive: Boolean get() = listing?.readOnly == false

    /** 这里的东西删掉后去哪里；不能删时为 null，不显示按钮。 */
    val deletes: DeleteKind? get() = listing?.deletes

    /** 正等着用户确认，或正在删的；窗口据此显示。 */
    var deletion by mutableStateOf<Deletion?>(null)
        private set
    val canCreateFolder: Boolean get() = canReceive && listing?.photos == false

    /** 显示的各行：文件夹在前。 */
    val rows: List<FileInfo> by derivedStateOf {
        listing
            ?.entries
            .orEmpty()
            .filter { showHidden || !it.hidden }
            .sortedWith(comparator(sort))
    }

    val allSelected: Boolean by derivedStateOf { rows.isNotEmpty() && selected.size == rows.size }

    /** 选中的总大小；选了文件夹、系统没说大小时不知道，为 null。 */
    val selectedBytes: Long? by derivedStateOf {
        val chosen = rows.filter { it.name in selected }
        if (chosen.any { it.folder || it.size == null }) null else chosen.sumOf { it.size ?: 0 }
    }

    /** 第一次打开：先到“下载”，没有就到个人文件夹。已经打开过的留在原处。 */
    fun start() {
        if (listing != null || loading) return
        load {
            places = browser.places()
            val first =
                listOf(PlaceKind.DOWNLOADS, PlaceKind.HOME, PlaceKind.DISK).firstNotNullOfOrNull { kind ->
                    places.firstOrNull { it.kind == kind.code }
                } ?: places.firstOrNull() ?: throw FileStoreException(FileProblem.NOT_FOUND)
            target = first.path to null
            show(browser.list(first.path))
        }
    }

    fun open(path: String) = go(path, null)

    fun enter(folder: String) {
        path?.let { go(it, folder) }
    }

    fun up() {
        listing?.parent?.let { go(it, null) }
    }

    fun back() {
        val previous = history.lastOrNull() ?: return
        go(previous, null, onArrived = { history.removeAt(history.lastIndex) })
    }

    private fun go(
        path: String,
        name: String?,
        onArrived: () -> Unit = {
            this.path?.let {
                history += it
                if (history.size > MAX_HISTORY) history.removeAt(0)
            }
        },
    ) {
        target = path to name
        load {
            val next = browser.list(path, name)
            if (next.path != this.path) {
                onArrived()
                selected = emptySet()
            }
            show(next)
        }
    }

    /** 重新读一遍；还没有打开过、上次没去成时再试一次。 */
    fun refresh() {
        val again = target.takeIf { problem != null } ?: path?.let { it to null }
        if (again == null) start() else go(again.first, again.second)
    }

    /** 位置栏打开时更新磁盘与剩余空间；没读到就用上次的。 */
    fun refreshPlaces() {
        scope.launch {
            try {
                places = browser.places()
            } catch (_: FileStoreException) {
                // 见上。
            }
        }
    }

    /** 新建后选中它，方便接着往里发。 */
    fun createFolder(name: String) {
        val here = path ?: return
        load {
            val created = browser.createFolder(here, name)
            show(browser.list(here))
            selected = setOf(created)
        }
    }

    /** 先问一句再删。 */
    fun askToDelete() {
        val kind = deletes ?: return
        val chosen = rows.filter { it.name in selected }
        if (chosen.isNotEmpty()) deletion = Deletion(chosen.map { it.name }, chosen.any { it.folder }, kind)
    }

    /** 问的时候勾选、文件夹可能都变了，删的是问过的那几项。 */
    fun confirmDeletion() {
        val asked = deletion?.takeIf { !it.running } ?: return
        val here = path ?: return
        deletion = asked.copy(running = true, problem = null)
        scope.launch {
            val problem =
                try {
                    browser.delete(here, asked.names)
                    null
                } catch (e: FileStoreException) {
                    e.problem
                }
            deletion = problem?.let { asked.copy(running = false, problem = it) }
            // 中途失败时前面的已经删了，列表也要更新。
            if (path == here) refresh()
        }
    }

    fun dismissDeletion() {
        if (deletion?.running != true) deletion = null
    }

    fun toggle(name: String) {
        selected = if (name in selected) selected - name else selected + name
    }

    fun toggleAll() {
        selected = if (allSelected) emptySet() else rows.mapTo(mutableSetOf()) { it.name }
    }

    fun clearSelection() {
        selected = emptySet()
    }

    fun toggleHidden() {
        showHidden = !showHidden
        selected = selected intersect rows.mapTo(mutableSetOf()) { it.name }
    }

    private fun show(next: FolderListing) {
        listing = next
        selected = selected intersect rows.mapTo(mutableSetOf()) { it.name }
    }

    /** 只认最后一次：慢的磁盘上连点几下时，先点的结果后到也不能把界面带回去。 */
    private fun load(block: suspend () -> Unit) {
        job?.cancel()
        loading = true
        problem = null
        job =
            scope.launch {
                try {
                    block()
                    loading = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FileStoreException) {
                    problem = e.problem
                    loading = false
                }
            }
    }

    private companion object {
        const val MAX_HISTORY = 50
    }
}

private fun comparator(sort: FileSort): Comparator<FileInfo> {
    val byName = Comparator<FileInfo> { a, b -> compareNames(a.name, b.name) }
    val column: Comparator<FileInfo> =
        when (sort.column) {
            FileColumn.NAME -> byName
            FileColumn.MODIFIED -> compareBy { it.modified ?: 0 }
            FileColumn.SIZE -> compareBy { it.size ?: 0 }
        }
    return compareByDescending<FileInfo> { it.folder }.then(if (sort.descending) column.reversed() else column).then(byName)
}

/** 名字按人的习惯排：不分大小写，里面的数字按数值（“第 2 集”在“第 10 集”前面）。 */
internal fun compareNames(
    a: String,
    b: String,
): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i].isAsciiDigit() && b[j].isAsciiDigit()) {
            val first = a.numberAt(i)
            val second = b.numberAt(j)
            val order = first.trimStart('0').let { x -> second.trimStart('0').let { y -> compareValuesBy(x, y, { it.length }, { it }) } }
            if (order != 0) return order
            i += first.length
            j += second.length
        } else {
            val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
            if (order != 0) return order
            i += 1
            j += 1
        }
    }
    return (a.length - i).compareTo(b.length - j).takeIf { it != 0 } ?: a.compareTo(b)
}

private fun Char.isAsciiDigit() = this in '0'..'9'

private fun String.numberAt(start: Int): String = substring(start, (start..length).first { it == length || !this[it].isAsciiDigit() })
