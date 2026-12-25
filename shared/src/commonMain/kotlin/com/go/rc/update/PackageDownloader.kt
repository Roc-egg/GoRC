package com.go.rc.update

import com.go.rc.core.log.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

sealed interface DownloadResult {
    class Done(
        val path: String,
    ) : DownloadResult

    class Failed(
        val reason: UpdateFailure,
    ) : DownloadResult
}

/** 下载安装包并核对 SHA-256；中断后接着下，国内连 GitHub 常常断。 */
fun interface PackageDownloader {
    suspend fun download(
        url: String,
        directory: String,
        fileName: String,
        sha256: String,
        onProgress: (Float?) -> Unit,
    ): DownloadResult
}

internal class HttpPackageDownloader(
    private val http: HttpClient,
    /** 经 CryptoProvider（ADR-017）。 */
    private val sha256: suspend (ByteArray) -> ByteArray,
    private val dispatcher: CoroutineDispatcher,
    private val retryDelayMillis: Long = 2_000,
) : PackageDownloader {
    override suspend fun download(
        url: String,
        directory: String,
        fileName: String,
        sha256: String,
        onProgress: (Float?) -> Unit,
    ): DownloadResult =
        withContext(dispatcher) {
            val folder = Path(directory)
            SystemFileSystem.createDirectories(folder)
            val target = Path(folder, fileName)
            val partial = Path(folder, "$fileName.part")
            // 只留这一次要用的：以前版本的安装包不会再用到，每个都有几十兆。
            SystemFileSystem.list(folder).filter { it.name != fileName && it.name != partial.name }.forEach {
                SystemFileSystem.delete(it, mustExist = false)
            }
            if (SystemFileSystem.exists(target) && matches(target, sha256)) return@withContext DownloadResult.Done(target.toString())
            repeat(ATTEMPTS) { attempt ->
                if (attempt > 0) delay(retryDelayMillis)
                val complete =
                    try {
                        fetch(url, partial, onProgress)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.i(LOG_TAG) { "下载中断（第 ${attempt + 1} 次）：${e::class.simpleName}" }
                        false
                    }
                if (complete) {
                    if (!matches(partial, sha256)) {
                        Log.w(LOG_TAG) { "安装包的校验值不对，已删除" }
                        SystemFileSystem.delete(partial, mustExist = false)
                        return@withContext DownloadResult.Failed(UpdateFailure.CHECKSUM)
                    }
                    SystemFileSystem.atomicMove(partial, target)
                    return@withContext DownloadResult.Done(target.toString())
                }
            }
            DownloadResult.Failed(UpdateFailure.DOWNLOAD)
        }

    /** 从已有的部分接着下；返回 false 表示服务器拒绝。 */
    private suspend fun fetch(
        url: String,
        partial: Path,
        onProgress: (Float?) -> Unit,
    ): Boolean {
        val existing = SystemFileSystem.metadataOrNull(partial)?.size ?: 0L
        return http.prepareGet(url) { if (existing > 0) header(HttpHeaders.Range, "bytes=$existing-") }.execute { response ->
            val resumed = response.status == HttpStatusCode.PartialContent
            when {
                // 上次其实已经下完了，只是没来得及改名。
                response.status == HttpStatusCode.RequestedRangeNotSatisfiable -> {
                    return@execute true
                }

                !resumed && response.status != HttpStatusCode.OK -> {
                    Log.i(LOG_TAG) { "下载失败：HTTP ${response.status.value}" }
                    return@execute false
                }
            }
            var received = if (resumed) existing else 0L
            val total = response.contentLength()?.let { it + received }?.takeIf { it in 1..MAX_PACKAGE_BYTES }
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(BUFFER_BYTES)
            var reported = -1
            SystemFileSystem.sink(partial, append = resumed).buffered().use { sink ->
                while (true) {
                    val count = channel.readAvailable(buffer)
                    if (count < 0) break
                    sink.write(buffer, 0, count)
                    received += count
                    check(received <= MAX_PACKAGE_BYTES) { "安装包过大" }
                    val percent = total?.let { (received * 100 / it).toInt() } ?: 0
                    if (percent != reported) {
                        reported = percent
                        onProgress(total?.let { received.toFloat() / it })
                    }
                }
            }
            total == null || received == total
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun matches(
        file: Path,
        expected: String,
    ): Boolean {
        val bytes = SystemFileSystem.source(file).buffered().use { it.readByteArray() }
        return sha256(bytes).toHexString() == expected
    }

    private companion object {
        const val LOG_TAG = "update"
        const val ATTEMPTS = 4
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_PACKAGE_BYTES = 500L * 1024 * 1024
    }
}
