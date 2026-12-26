package com.go.rc.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 检查更新：什么算新版本、每个平台能做什么、失败后怎样（ADR-037）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateManagerTest {
    private val hash = "ab".repeat(32)

    private fun sums(version: String) =
        listOf(
            "android.apk",
            "macos-arm64.dmg",
            "windows-x64-setup.msi",
            "server.tar.gz",
        ).joinToString("\n") { "$hash  GoRC-$version-$it" } +
            "\n$hash  LICENSE.txt\n"

    private class FakeSource(
        var next: () -> Release?,
    ) : ReleaseSource {
        override suspend fun latest() = next()

        override fun pageUrl(version: AppVersion) = "https://example/$version"

        override fun downloadUrl(
            version: AppVersion,
            fileName: String,
        ) = "https://example/$version/$fileName"
    }

    private class FakeInstaller(
        override val packageSuffix: String = "-macos-arm64.dmg",
        val result: UpdateFailure = UpdateFailure.CANCELLED,
    ) : UpdateInstaller {
        val installed = mutableListOf<String>()
        override val downloadDirectory = "/tmp/x"

        override suspend fun install(
            file: String,
            version: AppVersion,
        ): UpdateFailure {
            installed += file
            return result
        }
    }

    private fun TestScope.manager(
        source: ReleaseSource,
        installer: UpdateInstaller? = null,
        reload: (() -> Unit)? = null,
        downloader: PackageDownloader = PackageDownloader { url, _, _, _, _ -> DownloadResult.Done(url) },
    ) = UpdateManager(source, installer, downloader, AppVersion(0, 2, 0), reload, TestScope(UnconfinedTestDispatcher(testScheduler)))

    @Test
    fun checksumFileGivesVersionAndPackages() {
        val release = parseChecksums(sums("0.10.3"))!!
        assertEquals(AppVersion(0, 10, 3), release.version)
        assertTrue(release.version > AppVersion(0, 9, 12), "按数字比较，不按字符串")
        assertEquals(
            setOf("android.apk", "macos-arm64.dmg", "windows-x64-setup.msi", "server.tar.gz"),
            release.checksums.keys
                .map {
                    it.removePrefix("GoRC-0.10.3-")
                }.toSet(),
        )
        assertNull(parseChecksums("<html>404</html>"))
        assertNull(parseChecksums(sums("0.3.0") + sums("0.4.0")), "版本不一致的文件整份不用")
        assertNull(parseChecksums("$hash  GoRC-0.3.0-../../evil"), "文件名要拼进路径，只认自己的格式")
        assertNull(parseChecksums("$hash  GoRC-0.3.0-beta.1/x.dmg"))
    }

    @Test
    fun notesBecomePlainText() {
        val markdown = "这个版本**更快**。\n\n> 提醒\n\n## 新功能\n\n- **隐私屏**：见 [说明](https://x)\n\n| a | b |\n\n## 下载\n\n不要"
        assertEquals("这个版本更快。\n\n新功能\n\n• 隐私屏：见 说明", plainNotes(markdown))
    }

    @Test
    fun onlyNewerVersionsAreOffered() =
        runTest {
            val source = FakeSource { parseChecksums(sums("0.2.0")) }
            val manager = manager(source, FakeInstaller())
            manager.check(quiet = true)
            assertEquals(UpdateState.UpToDate, manager.state.value)
            source.next = { parseChecksums(sums("0.1.9")) }
            manager.check(quiet = true)
            assertEquals(UpdateState.UpToDate, manager.state.value)
            source.next = { parseChecksums(sums("0.3.0")) }
            manager.check(quiet = true)
            assertEquals(UpdateAction.INSTALL, assertIs<UpdateState.Available>(manager.state.value).update.action)
        }

    @Test
    fun platformsWithoutAPackageOpenThePage() =
        runTest {
            val source = FakeSource { parseChecksums(sums("0.3.0")) }
            for (manager in listOf(manager(source), manager(source, FakeInstaller("-linux-amd64.deb")))) {
                manager.check(quiet = true)
                val update = assertIs<UpdateState.Available>(manager.state.value).update
                assertEquals(UpdateAction.OPEN_PAGE, update.action)
                assertEquals("https://example/0.3.0", update.pageUrl)
            }
        }

    /** 自动检查失败不打扰；手动检查要给出结果。 */
    @Test
    fun quietFailuresStaySilent() =
        runTest {
            val manager = manager(FakeSource { error("offline") })
            manager.check(quiet = true)
            assertEquals(UpdateState.Idle, manager.state.value)
            manager.check(quiet = false)
            assertEquals(UpdateState.CheckFailed, manager.state.value)
        }

    @Test
    fun downloadsThenInstallsAndCanRetry() =
        runTest {
            val installer = FakeInstaller()
            val manager = manager(FakeSource { parseChecksums(sums("0.3.0")) }, installer)
            manager.check(quiet = true)
            manager.start()
            assertEquals(UpdateFailure.CANCELLED, assertIs<UpdateState.Failed>(manager.state.value).reason)
            manager.start()
            assertEquals(List(2) { "https://example/0.3.0/GoRC-0.3.0-macos-arm64.dmg" }, installer.installed)
        }

    @Test
    fun aBadDownloadIsNeverInstalled() =
        runTest {
            val installer = FakeInstaller()
            val manager =
                manager(FakeSource { parseChecksums(sums("0.3.0")) }, installer, downloader = {
                    _,
                    _,
                    _,
                    _,
                    _,
                    ->
                    DownloadResult.Failed(UpdateFailure.CHECKSUM)
                })
            manager.check(quiet = true)
            manager.start()
            assertEquals(UpdateFailure.CHECKSUM, assertIs<UpdateState.Failed>(manager.state.value).reason)
            assertTrue(installer.installed.isEmpty())
        }

    @Test
    fun cancellingKeepsTheOffer() =
        runTest {
            val never = CompletableDeferred<DownloadResult>()
            val installer = FakeInstaller()
            val manager = manager(FakeSource { parseChecksums(sums("0.3.0")) }, installer, downloader = { _, _, _, _, _ -> never.await() })
            manager.check(quiet = true)
            manager.start()
            assertIs<UpdateState.Downloading>(manager.state.value)
            manager.check(quiet = true)
            assertIs<UpdateState.Downloading>(manager.state.value, "下载时再检查不能打断")
            manager.cancel()
            assertIs<UpdateState.Available>(manager.state.value)
            assertTrue(installer.installed.isEmpty())
        }

    /** 网页版看自己网站上部署的版本；旧的部署没有 version.json，可能返回首页的 HTML。 */
    @Test
    fun webReloadsWhenTheSiteWasUpdated() =
        runTest {
            var reloaded = false
            var body = "<!DOCTYPE html>"
            val manager = manager(DeployedVersion { body }, reload = { reloaded = true })
            manager.check(quiet = true)
            assertEquals(UpdateState.Idle, manager.state.value)
            body = """{"version":"0.3.0"}"""
            manager.check(quiet = true)
            assertEquals(UpdateAction.RELOAD, assertIs<UpdateState.Available>(manager.state.value).update.action)
            assertFalse(reloaded)
            manager.start()
            assertTrue(reloaded)
        }
}
