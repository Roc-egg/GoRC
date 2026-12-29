package com.go.rc.update

import com.go.rc.core.log.Log
import com.go.rc.system.installedByMsi
import com.go.rc.system.powerShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * 桌面应用内更新（ADR-037）；[appPath] 为 jpackage 启动器的路径（系统属性 `jpackage.app-path`）。
 * 开发运行、免安装版、没有写权限的位置返回 null，只提示去下载。
 */
fun desktopUpdateInstaller(
    cacheDir: String,
    appPath: String? = System.getProperty("jpackage.app-path"),
): UpdateInstaller? {
    val launcher = appPath?.let(::File)?.takeIf { it.isFile } ?: return null
    val downloads = File(cacheDir, "updates").path
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val arm = System.getProperty("os.arch") == "aarch64"
    return when {
        os.startsWith("mac") && arm -> {
            macBundle(launcher)?.let {
                MacUpdateInstaller(it, downloads, handOver = { app ->
                    handOverSecrets(app)
                })
            }
        }

        // 免安装版装 MSI 会变成两份。
        os.startsWith("windows") && !arm && installedByMsi(launcher) -> {
            WindowsUpdateInstaller(launcher, downloads)
        }

        else -> {
            null
        }
    }
}

/** 启动器所在的 GoRC.app；不能就地替换时返回 null。 */
internal fun macBundle(launcher: File): File? {
    val bundle = launcher.parentFile?.parentFile?.parentFile ?: return null
    val parent = bundle.parentFile ?: return null
    return bundle.takeIf {
        it.name.endsWith(".app") &&
            // 直接从下载目录打开、没有拖进“应用程序”时，系统在一个只读的临时位置运行它。
            "/AppTranslocation/" !in it.path &&
            // 本机编译出来的包：换成发布版会丢掉开发签名与系统授权。
            "/build/compose/binaries/" !in it.path &&
            Files.isWritable(parent.toPath())
    }
}

/**
 * macOS：从 DMG 里取出新的 GoRC.app，验过签名完整、标识一致后放到旧应用旁边，把机密交给它（[handOver]，ADR-039），
 * 应用退出后由一个小脚本换上并重新打开。换不成时把旧的放回去。
 */
internal class MacUpdateInstaller(
    private val bundle: File,
    override val downloadDirectory: String,
    /** 换好之后怎么打开；测试里换掉。 */
    private val reopen: String = "/usr/bin/open",
    private val handOver: suspend (File) -> Unit = {},
    private val quit: suspend () -> Unit = ::quitApp,
) : UpdateInstaller {
    override val packageSuffix: String = "-macos-arm64.dmg"

    override suspend fun install(
        file: String,
        version: AppVersion,
    ): UpdateFailure =
        withContext(Dispatchers.IO) {
            val staged = File(bundle.parentFile, ".GoRC-$version-${UUID.randomUUID()}.app")
            if (!stage(File(file), staged)) {
                staged.deleteRecursively()
                return@withContext UpdateFailure.INSTALL
            }
            // 放在最后：交出去以后，旧版本自己再读就会弹窗。
            handOver(staged)
            swapAfterExit(ProcessHandle.current().pid(), staged)
            quit()
            UpdateFailure.INSTALL
        }

    /** 把 DMG 里的应用复制到 [staged] 并检查；与旧应用同在一个目录，之后改名就能换上，不会换到一半。 */
    internal fun stage(
        dmg: File,
        staged: File,
    ): Boolean {
        val mount = Files.createTempDirectory("gorc-update").toFile()
        try {
            if (!run(
                    "/usr/bin/hdiutil",
                    "attach",
                    // 下载后已经核对过 SHA-256，不用系统再校验一遍（要多等几秒）。
                    "-noverify",
                    "-nobrowse",
                    "-readonly",
                    "-noautoopen",
                    "-mountpoint",
                    mount.path,
                    dmg.path,
                )
            ) {
                return false
            }
            val source = File(mount, APP_NAME)
            if (!source.isDirectory || !run("/usr/bin/ditto", source.path, staged.path)) return false
        } finally {
            run("/usr/bin/hdiutil", "detach", "-force", mount.path)
            mount.delete()
        }
        // 应用包里的任何一个文件损坏或被改过都过不了；标识不一致就不是 GoRC。
        return run("/usr/bin/codesign", "--verify", "--deep", "--strict", staged.path) && identifier(staged) == identifier(bundle)
    }

    internal fun swapAfterExit(
        pid: Long,
        staged: File,
    ): Process {
        val script = File(downloadDirectory, "replace.sh").apply { writeText(REPLACE_SCRIPT) }
        val backup = File(bundle.parentFile, ".GoRC-previous-${UUID.randomUUID()}.app")
        return ProcessBuilder("/bin/sh", script.path, pid.toString(), staged.path, bundle.path, backup.path, reopen)
            .redirectErrorStream(true)
            .redirectOutput(File(downloadDirectory, "replace.log"))
            .start()
    }

    private fun identifier(app: File): String? =
        output("/usr/libexec/PlistBuddy", "-c", "Print :CFBundleIdentifier", File(app, "Contents/Info.plist").path)

    private companion object {
        const val APP_NAME = "GoRC.app"

        /** 等旧进程退出（最多 30 秒，没退出就不动），用改名替换；失败时放回旧应用。最后总会重新打开。 */
        val REPLACE_SCRIPT =
            """
            |pid=${'$'}1; staged=${'$'}2; target=${'$'}3; backup=${'$'}4; reopen=${'$'}5
            |i=0
            |while kill -0 "${'$'}pid" 2>/dev/null; do
            |  i=${'$'}((i + 1))
            |  if [ "${'$'}i" -gt 150 ]; then rm -rf "${'$'}staged"; echo "应用没有退出，放弃更新"; exit 1; fi
            |  sleep 0.2
            |done
            |if mv "${'$'}target" "${'$'}backup"; then
            |  if mv "${'$'}staged" "${'$'}target"; then rm -rf "${'$'}backup"; echo "已更新"; else mv "${'$'}backup" "${'$'}target"; echo "换不上，已放回旧版本"; fi
            |fi
            |rm -rf "${'$'}staged"
            |"${'$'}reopen" "${'$'}target"
            |
            """.trimMargin()
    }
}

/**
 * Windows：应用退出后由 msiexec 升级安装（MSI 的升级标识不变，会替换旧版本，并装到原来的目录），装完重新打开。
 *
 * 先把安装包复制到临时目录：缓存目录在默认的安装目录里面，升级时会随旧版本一起删掉，不能边装边删自己。
 */
internal class WindowsUpdateInstaller(
    private val launcher: File,
    override val downloadDirectory: String,
    private val quit: suspend () -> Unit = ::quitApp,
) : UpdateInstaller {
    /**
     * 不能改回 `-windows-x64.msi`：0.3.0 按那个名字找安装包，而它的更新会把自己卸载掉却装不上新版；
     * 找不到就只会打开下载页。
     */
    override val packageSuffix: String = "-windows-x64-setup.msi"

    override suspend fun install(
        file: String,
        version: AppVersion,
    ): UpdateFailure =
        withContext(Dispatchers.IO) {
            powerShell(
                SCRIPT,
                mapOf(
                    "GORC_UPDATE_PID" to ProcessHandle.current().pid().toString(),
                    "GORC_UPDATE_MSI" to File(file).path,
                    "GORC_UPDATE_EXE" to launcher.path,
                ),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            quit()
            UpdateFailure.INSTALL
        }

    private companion object {
        const val SCRIPT =
            "Wait-Process -Id \$env:GORC_UPDATE_PID -Timeout 60 -ErrorAction SilentlyContinue\n" +
                "\$msi = Join-Path ([IO.Path]::GetTempPath()) ('GoRC-update-' + \$env:GORC_UPDATE_PID + '.msi')\n" +
                "Copy-Item -LiteralPath \$env:GORC_UPDATE_MSI -Destination \$msi -Force\n" +
                "Start-Process msiexec.exe -ArgumentList @('/i', ('\"' + \$msi + '\"'), '/passive', '/norestart') -Wait\n" +
                "Remove-Item -LiteralPath \$msi -Force -ErrorAction SilentlyContinue\n" +
                "Start-Process -FilePath \$env:GORC_UPDATE_EXE\n"
    }
}

/** 退出应用，让位给安装；正常退出会执行关闭钩子，引擎与会话随之收尾。 */
private suspend fun quitApp() {
    Log.i("update") { "退出应用以完成更新" }
    Thread { exitProcess(0) }.start()
    awaitCancellation()
}

private fun run(vararg command: String): Boolean = output(*command) != null

/** 成功（退出码 0）时返回输出，否则为 null。 */
private fun output(vararg command: String): String? =
    try {
        val process =
            ProcessBuilder(*command)
                .redirectErrorStream(true)
                // 发布的 DMG 带许可协议，挂载前要翻完全文并输入 Y，否则按取消处理；用户第一次安装时已经同意过。
                .apply { environment()["PAGER"] = "cat" }
                .start()
        try {
            process.outputStream.use { it.write("Y\n".toByteArray()) }
        } catch (_: IOException) {
            // 不读输入的命令可能已经结束了。
        }
        val text = process.inputStream.bufferedReader().readText()
        if (process.waitFor(2, TimeUnit.MINUTES) && process.exitValue() == 0) {
            text.trim()
        } else {
            Log.w("update") { "${File(command[0]).name} 失败：${text.trim().take(200)}" }
            null
        }
    } catch (e: IOException) {
        Log.w("update", e) { "无法运行 ${command[0]}" }
        null
    }
