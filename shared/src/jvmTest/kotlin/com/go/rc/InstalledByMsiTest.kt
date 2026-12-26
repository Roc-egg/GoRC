package com.go.rc

import com.go.rc.system.installedByMsi
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstalledByMsiTest {
    /** 安装目录由用户选：装在哪里都要认得出安装版，解压到任何地方的免安装版都不算。 */
    @Test
    fun recognisesTheInstalledVersionByItsMarkerNotItsPath() {
        val root = Files.createTempDirectory("gorc-msi").toFile()
        try {
            val launcher = File(root, "软件/GoRC/GoRC.exe").apply { parentFile.mkdirs() }
            launcher.writeText("")
            assertFalse(installedByMsi(launcher), "免安装版")
            File(launcher.parentFile, "app").mkdirs()
            File(launcher.parentFile, "app/installed-by-msi").writeText("GoRC")
            assertTrue(installedByMsi(launcher), "安装版")
        } finally {
            root.deleteRecursively()
        }
    }
}
