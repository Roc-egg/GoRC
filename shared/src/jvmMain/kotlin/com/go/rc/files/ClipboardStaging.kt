package com.go.rc.files

import com.go.rc.core.log.Log
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 经剪贴板收到的文件放在 [root] 里，每次一个文件夹（ADR-044）。
 *
 * 剪贴板里只有路径，用户什么时候粘贴、粘贴要多久都不知道：还在剪贴板里的不能删；换成别的内容以后再留半小时，
 * 等文件管理器把大文件复制完。应用退出时不删，剪贴板里的还能粘贴，下次启动时再清。
 */
class ClipboardStaging internal constructor(
    private val root: Path,
    /** 剪贴板里现在的文件；读不到时为 null，这时什么也不删。 */
    private val current: () -> List<Path>?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(root: Path, clipboard: ClipboardAccess) : this(
        root,
        { (clipboard.read() as? ClipboardContent.Files)?.paths?.map(Path::of).orEmpty() },
    )

    private var timer: ScheduledExecutorService? = null

    /** 启动时叫一次：没有上次留下的就什么也不做。 */
    fun start() = schedule()

    fun newFolder(): Path {
        Files.createDirectories(root)
        return Files.createDirectory(root.resolve(UUID.randomUUID().toString())).also { schedule() }
    }

    @Synchronized
    private fun schedule() {
        if (timer != null || !Files.isDirectory(root)) return
        timer =
            Executors.newSingleThreadScheduledExecutor { Thread(it, "clipboard-files").apply { isDaemon = true } }.also {
                it.scheduleWithFixedDelay(::sweep, 1, CHECK_MINUTES, TimeUnit.MINUTES)
            }
    }

    /** 还在剪贴板里的更新时间，其余的放够了就删。 */
    internal fun sweep() {
        runCatching {
            val inUse = current() ?: return
            Files.newDirectoryStream(root).use { it.toList() }.forEach { folder ->
                when {
                    inUse.any { it.startsWith(folder) } -> {
                        Files.setLastModifiedTime(
                            folder,
                            java.nio.file.attribute.FileTime
                                .fromMillis(now()),
                        )
                    }

                    Files.getLastModifiedTime(folder).toMillis() < now() - KEEP_MILLIS -> {
                        deleteTree(folder)
                    }
                }
            }
        }.onFailure { Log.d("file") { "清理剪贴板的临时文件没有成功：${it::class.simpleName}" } }
    }

    private companion object {
        const val CHECK_MINUTES = 5L
        const val KEEP_MILLIS = 30 * 60 * 1000L
    }
}
