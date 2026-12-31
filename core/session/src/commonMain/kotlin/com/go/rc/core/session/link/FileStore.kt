package com.go.rc.core.session.link

import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 能翻看文件夹的地方：本机是 [FileStore]，对方是 [FileTransfers.remote]，界面的两栏用同一套代码。
 * 路径是所在那台设备自己的写法，只原样传来传去，不拼接。没有成功时抛出 [FileStoreException]。可以从任意线程调用。
 */
interface FileBrowser {
    /** 常用文件夹与各个磁盘。 */
    suspend fun places(): List<FilePlace>

    /** 列出 [path]；有 [name] 时列出其中的这个子文件夹。隐藏的也列，带上标记。 */
    suspend fun list(
        path: String,
        name: String? = null,
    ): FolderListing

    /** 返回清洗后真正用的名字；已经有同名的时失败。 */
    suspend fun createFolder(
        path: String,
        name: String,
    ): String

    /**
     * 删除 [path] 里的 [names]，文件夹连同里面的一起；去哪里见 [FolderListing.deletes]。不跟着符号链接走。
     * 有删不掉的就停下，抛出 [FileStoreException]；在它前面的已经删了。
     */
    suspend fun delete(
        path: String,
        names: List<String>,
    ): Unit = throw FileStoreException(FileProblem.INVALID)
}

data class FolderListing(
    val path: String,
    /** 上一级；已经到顶时为 null。 */
    val parent: String?,
    val entries: List<FileInfo>,
    /** 项太多，只列了前面的。 */
    val truncated: Boolean = false,
    /** 系统相册里的位置：只放得下照片与视频，不能新建文件夹，默认新的在前。 */
    val photos: Boolean = false,
    /** 什么也放不进来。 */
    val readOnly: Boolean = false,
    /** 这里的东西能不能删、删掉后去哪里；不能删时为 null。 */
    val deletes: DeleteKind? = null,
)

/** 宿主提供的文件读写（ADR-041）。[open]、[receive] 与它们返回的对象都在 [context] 上使用，可以阻塞。 */
interface FileStore : FileBrowser {
    val context: CoroutineContext get() = EmptyCoroutineContext

    /**
     * [path] 里的 [names] 展开成要发的清单：文件夹带上自己的名字，空文件夹也要列。可能要很久（从相册导出、从 iCloud 下载），
     * 用户取消时协程被取消，已经做了一半的由实现自己清掉。
     */
    suspend fun open(
        path: String,
        names: List<String>,
    ): List<OutgoingFile>

    /** 开始收一批放进 [into]，共 [totalBytes] 字节；放不下、不能写时抛出 [FileStoreException]。 */
    suspend fun receive(
        into: String,
        totalBytes: Long,
    ): FileInbox

    /** 经剪贴板收发时的读写（ADR-044）；不是桌面系统时为 null。 */
    val clipboard: ClipboardStore? get() = null
}

/** 剪贴板里的文件不在同一个文件夹里也能一起发，收到的放在应用自己的临时文件夹。 */
interface ClipboardStore {
    /** 与 [FileStore.open] 相同，[paths] 为完整路径。 */
    suspend fun open(paths: List<String>): List<OutgoingFile>

    /** 与 [FileStore.receive] 相同，放在哪里由实现决定、以后由它清理。 */
    suspend fun receive(totalBytes: Long): FileInbox

    /** 这些一共多大，只供显示；文件太多、一时算不完时为 null。 */
    suspend fun measure(paths: List<String>): Long?
}

/** 正在接收的一批文件：先写进临时位置，收齐一项才放到用户看得见的地方。 */
interface FileInbox {
    /** 新建一个空文件；[path] 已经清洗过，第一级是这一项的名字。[modified] 为原来的修改时间（Unix 毫秒）。 */
    suspend fun create(
        path: List<String>,
        modified: Long?,
    ): FileSink

    suspend fun createFolder(path: List<String>)

    /** [root] 这一项（一个文件，或整个文件夹）收齐了：移到最终位置，重名时改名。返回位置，供界面打开。 */
    suspend fun publish(root: String): String

    /** 这一批结束：删掉没有 [publish] 的内容。 */
    suspend fun close()
}

interface FileSink {
    suspend fun write(bytes: ByteArray)

    suspend fun close()
}

/** 要发出去的一项：[path] 用 `/` 分隔，传文件夹时带上文件夹名。 */
interface OutgoingFile {
    val path: String
    val size: Long

    /** Unix 毫秒。 */
    val modified: Long? get() = null

    /** 空文件夹：没有内容，不会读。 */
    val isFolder: Boolean get() = false

    /** 从 [offset] 起读最多 [length] 字节；读到末尾返回空。文件在传输途中变短、被删时抛出 [FileStoreException]。 */
    suspend fun read(
        offset: Long,
        length: Int,
    ): ByteArray

    /** 暂时不读了；换了连接后可能从前面的位置再读。 */
    suspend fun close()

    /** 这一批结束，不会再读：删掉为它准备的临时文件。 */
    suspend fun release() = Unit
}

class FileStoreException(
    val problem: FileProblem,
    cause: Throwable? = null,
) : Exception("文件操作没有成功：${problem.code}", cause)
