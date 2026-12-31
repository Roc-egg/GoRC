package com.go.rc.files

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.system.powerShell
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 桌面端的 [DiskFiles]；经剪贴板收到的放在 [clipboard] 里，为 null 时不能复制粘贴文件。 */
fun desktopFiles(
    platform: DevicePlatform = desktopPlatform(),
    clipboard: ClipboardStaging? = null,
): DiskFiles =
    DiskFiles(
        platform,
        findTrash = { desktopTrash(platform) },
        newClipboardFolder = clipboard?.let { { it.newFolder() } },
        findPlaces = { desktopPlaces(platform) },
    )

internal fun desktopPlatform(): DevicePlatform {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("windows") -> DevicePlatform.WINDOWS
        os.startsWith("mac") -> DevicePlatform.MACOS
        else -> DevicePlatform.LINUX
    }
}

/** 位置栏里的常用文件夹与磁盘；不存在的不列。名字只有磁盘的要显示，其余由界面按种类翻译。 */
internal fun desktopPlaces(platform: DevicePlatform): List<FilePlace> {
    val home = Path.of(System.getProperty("user.home"))
    val folders =
        when (platform) {
            DevicePlatform.WINDOWS -> windowsFolders
            DevicePlatform.LINUX -> xdgFolders(home)
            else -> emptyMap()
        }
    val usual =
        listOf(
            PlaceKind.HOME to home,
            PlaceKind.DESKTOP to (folders[PlaceKind.DESKTOP] ?: home.resolve("Desktop")),
            PlaceKind.DOWNLOADS to (folders[PlaceKind.DOWNLOADS] ?: home.resolve("Downloads")),
            PlaceKind.DOCUMENTS to (folders[PlaceKind.DOCUMENTS] ?: home.resolve("Documents")),
            PlaceKind.PICTURES to (folders[PlaceKind.PICTURES] ?: home.resolve("Pictures")),
        )
    return usual
        .filter { (_, path) -> Files.isDirectory(path) }
        .distinctBy { it.second }
        .map { (kind, path) -> FilePlace(kind.code, path.fileName?.toString() ?: path.toString(), path.toString()) } + disks(platform)
}

/** 网络磁盘断开时，问一下容量就可能卡上半分钟：各问各的，等 [DISK_TIMEOUT_MILLIS] 还没有答复就不显示容量。 */
private fun disks(platform: DevicePlatform): List<FilePlace> {
    val probes = diskRoots(platform).map { (name, root) -> Triple(name, root, CompletableFuture.supplyAsync { describe(name, root) }) }
    return probes.mapNotNull { (name, root, probe) ->
        runCatching { probe.get(DISK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
            .getOrElse { FilePlace(PlaceKind.DISK.code, name, root.toString()) }
    }
}

/** 没有放盘的光驱、读卡器返回 null。 */
private fun describe(
    name: String,
    root: Path,
): FilePlace? =
    runCatching {
        val store = Files.getFileStore(root)
        val label = if (name.endsWith(':') && store.name().isNotBlank()) "${store.name()} ($name)" else name
        FilePlace(PlaceKind.DISK.code, label, root.toString(), store.usableSpace)
    }.getOrNull()

private fun diskRoots(platform: DevicePlatform): List<Pair<String, Path>> =
    when (platform) {
        DevicePlatform.WINDOWS -> {
            FileSystems.getDefault().rootDirectories.map { it.toString().trimEnd('\\') to it }
        }

        DevicePlatform.MACOS -> {
            // 启动盘在这里是指向 `/` 的链接，名字就是用户起的那个。
            foldersIn(Path.of("/Volumes")).map { it.fileName.toString() to it.toRealPath() }.sortedBy { it.second.nameCount }
        }

        else -> {
            val user = System.getProperty("user.name")
            val mounted = listOf("/media/$user", "/run/media/$user", "/mnt").flatMap { foldersIn(Path.of(it)) }
            listOf("/" to Path.of("/")) + mounted.map { it.fileName.toString() to it }
        }
    }

private fun foldersIn(path: Path): List<Path> =
    runCatching { Files.newDirectoryStream(path) { Files.isDirectory(it) }.use { it.toList() } }.getOrDefault(emptyList())

/** `~/.config/user-dirs.dirs`：中文系统里“下载”文件夹就叫“下载”。 */
private fun xdgFolders(home: Path): Map<PlaceKind, Path> {
    val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() }?.let(::File) ?: home.resolve(".config").toFile()
    return runCatching { parseXdgFolders(File(config, "user-dirs.dirs").readText(), home) }.getOrDefault(emptyMap())
}

internal fun parseXdgFolders(
    text: String,
    home: Path,
): Map<PlaceKind, Path> {
    val keys =
        mapOf(
            "XDG_DESKTOP_DIR" to PlaceKind.DESKTOP,
            "XDG_DOWNLOAD_DIR" to PlaceKind.DOWNLOADS,
            "XDG_DOCUMENTS_DIR" to PlaceKind.DOCUMENTS,
            "XDG_PICTURES_DIR" to PlaceKind.PICTURES,
        )
    return Regex("""^\s*(XDG_\w+_DIR)="(.*)"\s*$""", RegexOption.MULTILINE)
        .findAll(text)
        .mapNotNull { found ->
            val (key, value) = found.destructured
            keys[key]?.let { it to Path.of(value.replace("\$HOME", home.toString())) }
        }.toMap()
}

/** 桌面、文档常被 OneDrive 挪走，“下载”也可以改位置，只有问系统才准。启动 PowerShell 要一会儿，只问一次。 */
private val windowsFolders: Map<PlaceKind, Path> by lazy {
    runCatching {
        val script =
            """
            [Console]::OutputEncoding = [Text.Encoding]::UTF8
            [Environment]::GetFolderPath('Desktop')
            (New-Object -ComObject Shell.Application).NameSpace('shell:Downloads').Self.Path
            [Environment]::GetFolderPath('MyDocuments')
            [Environment]::GetFolderPath('MyPictures')
            """.trimIndent()
        val process = powerShell(script, emptyMap()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.close()
        val output = CompletableFuture.supplyAsync { process.inputStream.readBytes().decodeToString() }
        val lines =
            try {
                output.get(POWERSHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS).lines().map { it.trim('\uFEFF', ' ', '\r') }
            } finally {
                process.destroy()
            }
        listOf(PlaceKind.DESKTOP, PlaceKind.DOWNLOADS, PlaceKind.DOCUMENTS, PlaceKind.PICTURES)
            .zip(lines)
            .filter { it.second.isNotEmpty() }
            .associate { it.first to Path.of(it.second) }
    }.getOrDefault(emptyMap())
}

private const val DISK_TIMEOUT_MILLIS = 2_000L
private const val POWERSHELL_TIMEOUT_SECONDS = 10L
