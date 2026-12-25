package com.go.rc.update

import com.go.rc.core.signal.platformHttpClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 从一个本机的假发布服务器检查、下载：跳转、断点续传、校验（ADR-037）。 */
class DownloadTest {
    private val content = Random(7).nextBytes(22_000_000)
    private val folder: File = Files.createTempDirectory("gorc-update-test").toFile()
    private val ranges = CopyOnWriteArrayList<String?>()

    /**
     * 头几次只发一部分（[CUT_BYTES]）就断开，模拟连 GitHub 时断时续。
     *
     * 断开时 Ktor 会丢掉通道里还没读走的数据，实测最多约 2 MB（读、写两个缓冲各 1 MB）。每次发的要明显比它多，
     * 否则机器一慢就一点也没存下，下一次只能从头来，测试时过时不过。
     */
    private var failures = 0
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/releases/latest/download/SHA256SUMS") { exchange ->
                exchange.responseHeaders.add("Location", "/files/SHA256SUMS")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/files/SHA256SUMS") { exchange ->
                val body = "${digest(content)}  GoRC-0.3.0-macos-arm64.dmg\n".encodeToByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/releases/download/v0.3.0/") { exchange ->
                val range = exchange.requestHeaders.getFirst("Range")
                ranges += range
                val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                exchange.sendResponseHeaders(if (range != null) 206 else 200, (content.size - start).toLong())
                val end = if (failures-- > 0) start + CUT_BYTES else content.size
                runCatching { exchange.responseBody.write(content, start, end - start) }
                exchange.close()
            }
            start()
        }
    private val base = "http://127.0.0.1:${server.address.port}/releases"
    private val http = platformHttpClient()
    private val source = GitHubReleases(http, base)
    private val downloader = HttpPackageDownloader(http, ::sha, Dispatchers.IO, retryDelayMillis = 10)

    @AfterTest
    fun tearDown() {
        server.stop(0)
        http.close()
        folder.deleteRecursively()
    }

    private fun sha(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    @OptIn(ExperimentalStdlibApi::class)
    private fun digest(data: ByteArray) = sha(data).toHexString()

    private suspend fun download(
        checksum: String,
        progress: (Float?) -> Unit = {},
    ) = downloader.download(source.downloadUrl(AppVersion(0, 3, 0), NAME), folder.path, NAME, checksum, progress)

    @Test
    fun findsTheLatestVersionThroughTheRedirect() =
        runBlocking {
            val release = source.latest()!!
            assertEquals(AppVersion(0, 3, 0), release.version)
            assertEquals(mapOf(NAME to digest(content)), release.checksums)
            assertNull(release.notes, "不是 GitHub 的地址没有说明")
        }

    @Test
    fun resumesInterruptedDownloads() =
        runBlocking {
            failures = 2
            File(folder, "GoRC-0.2.0-macos-arm64.dmg").writeText("上个版本留下的")
            val progress = mutableListOf<Float?>()
            val done = assertIs<DownloadResult.Done>(download(digest(content), progress::add))
            assertContentEquals(content, File(done.path).readBytes())
            assertEquals(3, ranges.size)
            assertNull(ranges[0])
            assertTrue(ranges.drop(1).all { it != null && it != "bytes=0-" }, "接着下，不从头来：$ranges")
            assertEquals(1f, progress.last())
            assertEquals(listOf(NAME), folder.list()!!.toList(), "旧的安装包与临时文件都清掉")
            // 已经下好的不再下一遍。
            assertIs<DownloadResult.Done>(download(digest(content)))
            assertEquals(3, ranges.size)
        }

    @Test
    fun wrongChecksumIsDeleted() =
        runBlocking {
            assertEquals(UpdateFailure.CHECKSUM, assertIs<DownloadResult.Failed>(download("00".repeat(32))).reason)
            assertTrue(folder.list()!!.isEmpty())
        }

    @Test
    fun givesUpAfterRepeatedFailuresButKeepsThePart() =
        runBlocking {
            failures = 100
            assertEquals(UpdateFailure.DOWNLOAD, assertIs<DownloadResult.Failed>(download(digest(content))).reason)
            assertFalse(File(folder, NAME).exists())
            assertTrue(File(folder, "$NAME.part").length() > 0)
        }

    private companion object {
        const val NAME = "GoRC-0.3.0-macos-arm64.dmg"
        const val CUT_BYTES = 5_000_000
    }
}
