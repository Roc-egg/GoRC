package com.go.rc.data

import com.go.rc.AppSettings
import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.log.LogSink
import com.go.rc.core.storage.DocumentStore
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.VersionedStore
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * 设置的读写：普通字段存文档 `settings`（版本 1），中继密码存安全存储条目 `relay-credential`。
 *
 * 安全存储不可用（桌面与鸿蒙在原生实现接入前、Web 隐私模式等）时设置照常保存，只是中继密码不落盘，
 * 记一条告警后继续——设置页不能因此不可用。
 */
internal class SettingsRepository(
    documents: DocumentStore,
    private val secrets: SecretStore,
    private val logSink: LogSink?,
) {
    private val store =
        VersionedStore(
            store = documents,
            key = SETTINGS_KEY,
            serializer = AppSettings.serializer(),
            currentVersion = 1,
            default = { AppSettings() },
            logSink = logSink,
        )

    /** 最近一次读到或写入的设置，用来跳过没有变化的保存。 */
    private var persisted: AppSettings? = null

    suspend fun load(): AppSettings {
        val settings = store.load().copy(relayCredential = readCredential())
        persisted = settings
        return settings
    }

    suspend fun save(settings: AppSettings) {
        val previous = persisted
        if (settings == previous) return
        if (previous == null || settings.withoutCredential() != previous.withoutCredential()) store.save(settings)
        if (settings.relayCredential != previous?.relayCredential) writeCredential(settings.relayCredential)
        persisted = settings
    }

    private suspend fun readCredential(): String =
        guarded("读取中继密码失败，按未设置处理") {
            secrets.get(RELAY_CREDENTIAL)?.decodeToString()
        } ?: ""

    private suspend fun writeCredential(credential: String) {
        guarded("中继密码未能保存到安全存储") {
            if (credential.isEmpty()) secrets.delete(RELAY_CREDENTIAL) else secrets.put(RELAY_CREDENTIAL, credential.encodeToByteArray())
        }
    }

    private suspend fun <T> guarded(
        message: String,
        block: suspend () -> T,
    ): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 异常只带条目名与平台错误码（SecretStore 约定），不含密码本身。
            warn(message, e)
            null
        }

    private fun AppSettings.withoutCredential() = copy(relayCredential = "")

    @OptIn(ExperimentalTime::class)
    private fun warn(
        message: String,
        throwable: Throwable,
    ) {
        logSink?.write(LogRecord(Clock.System.now().toEpochMilliseconds(), LogLevel.WARN, LOG_TAG, message, throwable))
    }

    companion object {
        const val SETTINGS_KEY = "settings"
        const val RELAY_CREDENTIAL = "relay-credential"
        private const val LOG_TAG = "settings"
    }
}
