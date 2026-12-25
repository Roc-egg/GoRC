package com.go.rc

import com.go.rc.system.LinuxAutostart
import com.go.rc.system.MacAutostart
import com.go.rc.system.desktopAutostart
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 登录后自启动：登记、取消、应用挪了位置、在系统设置里关掉。 */
class AutostartTest {
    private val root: File = Files.createTempDirectory("gorc-autostart").toFile()
    private val agents = File(root, "LaunchAgents")
    private val plist = File(agents, "com.go.rc.autostart.plist")
    private val calls = mutableListOf<List<String>>()
    private var disabled = "disabled services = {\n}"

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun mac(app: String = "/Applications/GoRC.app") =
        MacAutostart(File(app, "Contents/MacOS/GoRC"), agents) { arguments ->
            calls += arguments
            if (arguments.first() == "print-disabled") disabled else ""
        }

    @Test
    fun macWritesAValidLaunchAgent() =
        runBlocking {
            val autostart = mac("/Applications/R&D <工具>/GoRC.app")
            assertFalse(autostart.isEnabled())
            assertTrue(autostart.setEnabled(true))
            assertTrue("<string>/Applications/R&amp;D &lt;工具&gt;/GoRC.app</string>" in plist.readText())
            if (File("/usr/bin/plutil").canExecute()) {
                assertEquals(0, ProcessBuilder("/usr/bin/plutil", "-lint", "-s", plist.path).start().waitFor())
            }
            assertFalse(autostart.setEnabled(false))
            assertFalse(plist.exists())
        }

    @Test
    fun followsTheAppWhenItMoves() =
        runBlocking {
            mac("/Users/me/Downloads/GoRC.app").setEnabled(true)
            assertTrue(mac().isEnabled())
            assertTrue("<string>/Applications/GoRC.app</string>" in plist.readText())
        }

    /** 在“登录项”里关掉的显示为关；再从应用里打开时要撤销系统的停用，否则登录后还是不启动。 */
    @Test
    fun respectsTheSystemSwitch() =
        runBlocking {
            val autostart = mac()
            autostart.setEnabled(true)
            disabled = "disabled services = {\n\t\"com.go.rc.autostart\" => disabled\n}"
            assertFalse(autostart.isEnabled())
            calls.clear()
            autostart.setEnabled(true)
            assertTrue(calls.any { it.first() == "enable" && it[1].endsWith("/com.go.rc.autostart") }, "$calls")
        }

    @Test
    fun linuxQuotesThePath() =
        runBlocking {
            val directory = File(root, "autostart")
            val autostart = LinuxAutostart(File("/opt/my \"apps\"/100%/GoRC"), directory)
            assertTrue(autostart.setEnabled(true))
            val exec = File(directory, "gorc.desktop").readLines().single { it.startsWith("Exec=") }
            assertEquals("""Exec="/opt/my \\"apps\\"/100%%/GoRC" --autostart""", exec)
            assertFalse(autostart.setEnabled(false))
        }

    /** 默认只打开一次：之后关掉，重启应用也不会再打开；没有登记成功的下次再试。 */
    @Test
    fun turnsItselfOnOnlyOnce() =
        runBlocking {
            val autostart = mac()
            val first = applyAutostartDefault(AppSettings(), autostart)
            assertTrue(first.autostartDecided && autostart.isEnabled())
            autostart.setEnabled(false)
            assertEquals(first, applyAutostartDefault(first, autostart))
            assertFalse(autostart.isEnabled())

            var works = false
            val flaky = FakeAutostart(onByDefault = true) { works }
            assertFalse(applyAutostartDefault(AppSettings(), flaky).autostartDecided)
            works = true
            assertTrue(applyAutostartDefault(AppSettings(), flaky).autostartDecided)

            val portable = FakeAutostart(onByDefault = false) { true }
            assertTrue(applyAutostartDefault(AppSettings(), portable).autostartDecided)
            assertFalse(portable.isEnabled(), "免安装版不默认打开")
        }

    private class FakeAutostart(
        override val onByDefault: Boolean,
        private val works: () -> Boolean,
    ) : Autostart {
        private var enabled = false

        override suspend fun isEnabled() = enabled

        override suspend fun setEnabled(enabled: Boolean): Boolean {
            if (works()) this.enabled = enabled
            return this.enabled
        }
    }

    @Test
    fun onlyInstalledAppsOfferIt() {
        assertNull(desktopAutostart(appPath = null))
        assertNull(desktopAutostart(File(root, "没有这个文件").path))
    }
}
