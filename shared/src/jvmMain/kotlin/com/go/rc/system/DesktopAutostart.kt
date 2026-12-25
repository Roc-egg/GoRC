package com.go.rc.system

import com.go.rc.Autostart
import com.go.rc.core.log.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 由系统在登录后启动时带的参数：窗口最小化，不挡住用户正要做的事。 */
const val AUTOSTART_ARGUMENT = "--autostart"

/**
 * 桌面的登录后自启动；[appPath] 为 jpackage 启动器的路径（系统属性 `jpackage.app-path`），开发运行时没有，返回 null。
 *
 * - macOS：`~/Library/LaunchAgents` 里的一份 plist，“系统设置 → 通用 → 登录项”里看得到、也能关；
 * - Windows：当前用户的 `Run` 注册表项，任务管理器的“启动应用”里看得到、也能关；
 * - Linux：`~/.config/autostart` 里的 .desktop 文件（XDG 规范）。
 *
 * 都只对当前用户生效，不需要管理员权限；登录之前应用不会运行（无人值守另行设计，docs/01 §7.6）。
 */
fun desktopAutostart(appPath: String? = System.getProperty("jpackage.app-path")): Autostart? {
    val launcher = appPath?.let(::File)?.takeIf { it.isFile } ?: return null
    // 从下载目录直接打开时，系统在一个随机的临时位置运行它；从安装盘里打开的，推出后就没有了。下次登录都找不到。
    if ("/AppTranslocation/" in launcher.path || launcher.path.startsWith("/Volumes/")) return null
    val home = File(System.getProperty("user.home"))
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("mac") -> {
            MacAutostart(launcher, File(home, "Library/LaunchAgents"))
        }

        os.startsWith("windows") -> {
            WindowsAutostart(launcher)
        }

        os.startsWith("linux") -> {
            val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() }?.let(::File) ?: File(home, ".config")
            LinuxAutostart(launcher, File(config, "autostart"))
        }

        else -> {
            null
        }
    }
}

/** 登记就是一个文件的平台：内容与现在的应用位置一致才算打开；应用挪了地方后，查询时顺手改正。 */
internal abstract class FileAutostart(
    private val file: File,
    private val content: String,
) : Autostart {
    override val onByDefault: Boolean = true

    /** 用户在系统设置里关掉了，但文件还在。 */
    protected open fun disabledBySystem(): Boolean = false

    /** 撤销上面的状态。 */
    protected open fun allow() = Unit

    override suspend fun isEnabled(): Boolean =
        withContext(Dispatchers.IO) {
            if (!file.isFile || disabledBySystem()) return@withContext false
            if (file.readText() != content) write()
            true
        }

    override suspend fun setEnabled(enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (enabled) {
                write()
                allow()
            } else {
                file.delete()
            }
            isEnabled()
        }

    private fun write() {
        try {
            file.parentFile.mkdirs()
            file.writeText(content)
        } catch (e: IOException) {
            Log.w(LOG_TAG, e) { "无法登记自启动" }
        }
    }
}

internal class MacAutostart(
    launcher: File,
    directory: File,
    private val launchctl: (List<String>) -> String? = { output(listOf("/bin/launchctl") + it) },
) : FileAutostart(File(directory, "$LABEL.plist"), plist(launcher)) {
    /** 在“登录项”里关掉的，launchd 单独记着，文件不会删。 */
    override fun disabledBySystem(): Boolean =
        launchctl(
            listOf("print-disabled", domain),
        ).orEmpty().lineSequence().any { "\"$LABEL\"" in it && ("disabled" in it || "true" in it) }

    override fun allow() {
        launchctl(listOf("enable", "$domain/$LABEL"))
    }

    private val domain: String by lazy { "gui/${output(listOf("/usr/bin/id", "-u")).orEmpty()}" }

    companion object {
        const val LABEL = "com.go.rc.autostart"

        /** 经 open 启动而不是直接运行程序：已经打开时不会再开一个；-g、-j 让它在后台、隐藏着打开。 */
        private fun plist(launcher: File): String {
            val bundle =
                launcher.parentFile
                    ?.parentFile
                    ?.parentFile
                    ?.takeIf { it.name.endsWith(".app") } ?: launcher
            val arguments = listOf("/usr/bin/open", "-g", "-j", "-a", bundle.path, "--args", AUTOSTART_ARGUMENT)
            return """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                |<plist version="1.0">
                |<dict>
                |    <key>Label</key>
                |    <string>$LABEL</string>
                |    <key>AssociatedBundleIdentifiers</key>
                |    <string>com.go.rc</string>
                |    <key>LimitLoadToSessionType</key>
                |    <string>Aqua</string>
                |    <key>ProgramArguments</key>
                |    <array>
                |${arguments.joinToString("\n") { "        <string>${it.escapeXml()}</string>" }}
                |    </array>
                |    <key>RunAtLoad</key>
                |    <true/>
                |</dict>
                |</plist>
                |
                """.trimMargin()
        }

        private fun String.escapeXml() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

internal class LinuxAutostart(
    launcher: File,
    directory: File,
) : FileAutostart(File(directory, "gorc.desktop"), entry(launcher)) {
    private companion object {
        fun entry(launcher: File): String {
            // 桌面条目规范：参数放在双引号里，其中的 " ` $ \ 要转义；% 是字段代码，写两个。
            val quoted = launcher.path.replace(Regex("""["`$\\]""")) { "\\\\" + it.value }.replace("%", "%%")
            return """
                |[Desktop Entry]
                |Type=Application
                |Name=GoRC
                |Name[zh_CN]=Go远程
                |Exec="$quoted" $AUTOSTART_ARGUMENT
                |Terminal=false
                |X-GNOME-Autostart-enabled=true
                |
                """.trimMargin()
        }
    }
}

internal class WindowsAutostart(
    private val launcher: File,
    override val onByDefault: Boolean = installedByMsi(launcher),
) : Autostart {
    override suspend fun isEnabled(): Boolean = run(CHECK)

    override suspend fun setEnabled(enabled: Boolean): Boolean = run(if (enabled) ENABLE + CHECK else DISABLE + CHECK)

    private suspend fun run(script: String): Boolean =
        withContext(Dispatchers.IO) {
            output(powerShell(PRELUDE + script, mapOf("GORC_AUTOSTART_EXE" to launcher.path)))?.trim() == "on"
        }

    private companion object {
        const val PRELUDE =
            "\$ErrorActionPreference = 'SilentlyContinue'\n" +
                "\$run = 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run'\n" +
                "\$approved = 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\StartupApproved\\Run'\n" +
                "\$value = '\"' + \$env:GORC_AUTOSTART_EXE + '\" $AUTOSTART_ARGUMENT'\n"
        const val ENABLE =
            "Set-ItemProperty -Path \$run -Name 'GoRC' -Value \$value -Type String\n" +
                "Remove-ItemProperty -Path \$approved -Name 'GoRC'\n"
        const val DISABLE = "Remove-ItemProperty -Path \$run -Name 'GoRC'\n"

        /** 在任务管理器里关掉的，系统记在 StartupApproved 里：第一个字节是奇数。应用挪了地方时顺手改正路径。 */
        const val CHECK =
            "\$current = (Get-ItemProperty -Path \$run).GoRC\n" +
                "\$flag = (Get-ItemProperty -Path \$approved).GoRC\n" +
                "if (\$current -and -not (\$flag -and (\$flag[0] % 2 -eq 1))) {\n" +
                "  if (\$current -ne \$value) { Set-ItemProperty -Path \$run -Name 'GoRC' -Value \$value -Type String }\n" +
                "  'on'\n" +
                "} else { 'off' }\n"
    }
}

/** MSI 按用户安装在 `%LOCALAPPDATA%\GoRC`；别处运行的是免安装版。 */
internal fun installedByMsi(launcher: File): Boolean {
    val home = System.getenv("LOCALAPPDATA") ?: return false
    return launcher.parentFile?.canonicalFile == File(home, "GoRC").canonicalFile
}

private const val LOG_TAG = "autostart"

private fun output(command: List<String>): String? = output(ProcessBuilder(command))

private fun output(builder: ProcessBuilder): String? =
    try {
        val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.close()
        val text = process.inputStream.bufferedReader().readText()
        if (process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) text.trim() else null
    } catch (e: IOException) {
        Log.w(LOG_TAG, e) { "查不到自启动的状态" }
        null
    }
