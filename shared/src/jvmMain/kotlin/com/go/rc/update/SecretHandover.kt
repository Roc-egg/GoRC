package com.go.rc.update

import com.go.rc.AutoUnlock
import com.go.rc.core.crypto.IDENTITY_SECRET_NAME
import com.go.rc.core.log.Log
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SecretStoreException
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/*
 * macOS 更新时把钥匙串里的机密交给新版本（ADR-039）。钥匙串记着条目是哪一版应用写的，换一版来读就弹窗要登录密码；而写入谁都可以，
 * 写了就归它。所以旧版本在退出之前用 TAKE_OVER_ARGUMENT 运行新版本，把内容给它，由它原样写一遍。条目只被覆盖、不会先删掉，
 * 中途断了也不会丢。两个版本要用同一张证书签名，否则写了也读不到。
 *
 * 启动参数与格式是两个版本之间的约定，不能改：每行“条目名 空格 Base64”，最后一行 END。没有收到最后一行就什么也不动。
 * 内容只走标准输入：命令行参数和环境变量，同一台电脑上的其他程序看得到。
 */

/** 只接手机密、不打开界面就退出；成功时退出码为 0。 */
const val TAKE_OVER_ARGUMENT = "--take-over-secrets"

private const val END = "end"

/** 应用存在安全存储里的全部条目。漏掉的，更新后读取时会弹窗。 */
private val HandedOver = listOf(IDENTITY_SECRET_NAME, AutoUnlock.SECRET_NAME, SettingsRepository.RELAY_CREDENTIAL)

/** 新版本这一边：从 [input] 接手，全部存好才返回 true。 */
fun takeOverSecrets(
    input: InputStream,
    store: SecretStore = platformSecretStore(null),
): Boolean {
    val lines = input.bufferedReader().readLines()
    if (lines.lastOrNull() != END) return false
    return try {
        val secrets =
            lines.dropLast(1).associate { line -> line.substringBefore(' ') to Base64.getDecoder().decode(line.substringAfter(' ')) }
        // 不认识的条目是这个版本已经不用的。
        runBlocking {
            HandedOver.all { name ->
                val value = secrets[name] ?: return@all true
                store.put(name, value)
                value.contentEquals(store.get(name))
            }
        }
    } catch (e: SecretStoreException) {
        Log.w(LOG_TAG, e) { "没有接手机密" }
        false
    } catch (_: IllegalArgumentException) {
        // 异常信息里可能带着内容，不记。
        Log.w(LOG_TAG) { "交来的机密格式不对" }
        false
    }
}

/**
 * 旧版本这一边：交给已经校验过、即将换上的 [app]。没有交成不影响更新，只是更新后系统会弹窗询问，与以前一样。
 */
internal suspend fun handOverSecrets(
    app: File,
    store: SecretStore = platformSecretStore(null),
    timeout: Duration = 20.seconds,
): Boolean {
    // 用户没有选过“始终允许”时，读取会弹窗，而且等着它时不能取消，所以放在单独的作用域里，到时间就不等了。
    val reading = CoroutineScope(Dispatchers.IO).async { readSecrets(store) }
    val secrets = withTimeoutOrNull(timeout) { reading.await() }
    if (secrets == null) {
        Log.w(LOG_TAG) { "读取机密超时，不交给新版本" }
        return false
    }
    if (secrets.isEmpty()) return true
    val done =
        try {
            withContext(Dispatchers.IO) { send(File(app, "Contents/MacOS/GoRC"), secrets, timeout) }
        } catch (e: IOException) {
            Log.w(LOG_TAG, e) { "无法运行新版本来接手机密" }
            false
        } finally {
            secrets.values.forEach { it.fill(0) }
        }
    Log.i(LOG_TAG) { if (done) "已把 ${secrets.size} 项机密交给新版本" else "新版本没有接手机密，更新后系统会询问" }
    return done
}

private suspend fun readSecrets(store: SecretStore): Map<String, ByteArray> =
    buildMap {
        for (name in HandedOver) {
            try {
                store.get(name)?.let { put(name, it) }
            } catch (e: SecretStoreException) {
                Log.w(LOG_TAG, e) { "读不到要交给新版本的 $name" }
            }
        }
    }

private fun send(
    launcher: File,
    secrets: Map<String, ByteArray>,
    timeout: Duration,
): Boolean {
    val process =
        ProcessBuilder(launcher.path, TAKE_OVER_ARGUMENT)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    try {
        process.outputStream.use { output ->
            for ((name, value) in secrets) {
                val encoded = Base64.getEncoder().encode(value)
                output.write("$name ".encodeToByteArray())
                output.write(encoded)
                output.write('\n'.code)
                encoded.fill(0)
            }
            output.write("$END\n".encodeToByteArray())
        }
        return process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS) && process.exitValue() == 0
    } finally {
        process.destroyForcibly()
    }
}

private const val LOG_TAG = "update"
