package com.go.rc.update

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 用真实的 DMG 走一遍 macOS 的替换：取出、验签、等旧进程退出、换上、重新打开（ADR-037）。其他系统上跳过。 */
class MacUpdateInstallerTest {
    private val mac = System.getProperty("os.name").startsWith("Mac")
    private val root: File = Files.createTempDirectory("gorc mac 更新").toFile()
    private val target = File(root, "应用 程序/GoRC.app")
    private val downloads = File(root, "updates").apply { mkdirs() }
    private val opened = File(root, "opened.txt")
    private val reopen =
        File(root, "reopen.sh").apply {
            writeText("#!/bin/sh\necho \"\$1\" >> \"${opened.path}\"\n")
            setExecutable(true)
        }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun installer() = MacUpdateInstaller(target, downloads.path, reopen.path, quit = {})

    private fun sh(vararg command: String) {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.toList()}：$text")
    }

    private fun app(
        at: File,
        version: String,
        identifier: String = "com.go.rc",
    ): File {
        val launcher = File(at, "Contents/MacOS/GoRC")
        launcher.parentFile.mkdirs()
        launcher.writeText("#!/bin/sh\necho $version\n")
        launcher.setExecutable(true)
        File(at, "Contents/Info.plist").writeText(
            """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>CFBundleIdentifier</key><string>$identifier</string>
            <key>CFBundleExecutable</key><string>GoRC</string><key>CFBundlePackageType</key><string>APPL</string></dict></plist>""",
        )
        sh("/usr/bin/codesign", "--force", "--deep", "--sign", "-", at.path)
        return at
    }

    private fun dmg(vararg build: (File) -> Unit): File {
        val content = File(root, "content").apply { mkdirs() }
        build.forEach { it(content) }
        val image = File(downloads, "GoRC-0.3.0-macos-arm64.dmg")
        sh(
            "/usr/bin/hdiutil",
            "create",
            "-quiet",
            "-ov",
            "-fs",
            "HFS+",
            "-format",
            "UDRO",
            "-size",
            "4m",
            "-srcfolder",
            content.path,
            image.path,
        )
        return image
    }

    private fun version(app: File) = File(app, "Contents/MacOS/GoRC").readText().lines()[1].removePrefix("echo ")

    @Test
    fun replacesTheAppAfterItQuits() {
        if (!mac) return
        app(target, "旧")
        val image = dmg({ app(File(it, "GoRC.app"), "新") })
        val staged = File(target.parentFile, ".GoRC-new.app")
        assertTrue(installer().stage(image, staged))
        // 代替正在运行的应用：没退出之前不能动它。
        val running = ProcessBuilder("/bin/sleep", "2").start()
        val swap = installer().swapAfterExit(running.pid(), staged)
        Thread.sleep(600)
        assertEquals("旧", version(target), "应用还在运行")
        assertTrue(swap.waitFor(20, TimeUnit.SECONDS))
        assertEquals("新", version(target))
        assertEquals(target.path, opened.readText().trim())
        assertEquals(listOf("GoRC.app"), target.parentFile.list()!!.toList(), "不留下临时文件")
    }

    /** 机密要交给校验过的新应用，而且是在旧应用退出之前（ADR-039）；校验不过的不交。 */
    @Test
    fun handsSecretsToTheVerifiedAppBeforeQuitting() {
        if (!mac) return
        app(target, "旧")
        val steps = mutableListOf<String>()
        val installer =
            MacUpdateInstaller(
                target,
                downloads.path,
                reopen.path,
                handOver = { steps += "交给${version(it)}" },
                quit = { steps += "退出" },
            )
        val image = dmg({ app(File(it, "GoRC.app"), "新") })
        runBlocking { installer.install(image.path, AppVersion(0, 3, 0)) }
        assertEquals(listOf("交给新", "退出"), steps)

        File(root, "content").deleteRecursively()
        steps.clear()
        val foreign = dmg({ app(File(it, "GoRC.app"), "新", identifier = "com.example.other") })
        runBlocking { installer.install(foreign.path, AppVersion(0, 3, 0)) }
        assertEquals(emptyList(), steps)
    }

    /** 换不上时把旧的放回去，应用照常能用。 */
    @Test
    fun keepsTheOldAppWhenTheNewOneIsMissing() {
        if (!mac) return
        app(target, "旧")
        val swap = installer().swapAfterExit(pid = 999_999, staged = File(target.parentFile, ".不存在.app"))
        assertTrue(swap.waitFor(20, TimeUnit.SECONDS))
        assertEquals("旧", version(target))
        assertEquals(target.path, opened.readText().trim())
    }

    @Test
    fun rejectsDamagedOrForeignApps() {
        if (!mac) return
        app(target, "旧")
        val damaged = dmg({ File(app(File(it, "GoRC.app"), "新"), "Contents/MacOS/GoRC").appendText("# 被改过\n") })
        assertEquals(UpdateFailure.INSTALL, runBlocking { installer().install(damaged.path, AppVersion(0, 3, 0)) })
        File(root, "content").deleteRecursively()
        val foreign = dmg({ app(File(it, "GoRC.app"), "新", identifier = "com.example.other") })
        assertEquals(UpdateFailure.INSTALL, runBlocking { installer().install(foreign.path, AppVersion(0, 3, 0)) })
        assertEquals("旧", version(target))
        assertEquals(listOf("GoRC.app"), target.parentFile.list()!!.toList())
        assertFalse(opened.exists())
    }

    @Test
    fun onlyInstalledAppsCanBeReplaced() {
        val launcher = File(target, "Contents/MacOS/GoRC")
        target.parentFile.mkdirs()
        assertNotNull(macBundle(launcher))
        assertNull(macBundle(File("/private/var/folders/x/AppTranslocation/1/d/GoRC.app/Contents/MacOS/GoRC")))
        assertNull(macBundle(File(root, "build/compose/binaries/main/app/GoRC.app/Contents/MacOS/GoRC")), "本机编译的包")
        assertNull(desktopUpdateInstaller(root.path, appPath = null), "开发运行")
    }
}
