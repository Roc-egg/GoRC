package com.go.rc.core.storage

import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.log.LogSink
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** 本地文档的 JSON 格式：未知字段忽略（同一版本内追加字段可前后兼容），默认值也写出，文件内容完整可读。 */
val StorageJson: Json =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

/** 把版本 N 的 `data` 转成版本 N + 1 的 `data`。 */
typealias DocumentMigration = (JsonElement) -> JsonElement

/**
 * 带版本号的 JSON 文档：文件内容为 `{"version":N,"data":…}`（docs/02 §8）。
 *
 * - 旧版本按 [migrations] 逐级升到 [currentVersion]（键为起始版本）；缺少某一级迁移时按损坏处理。
 * - 文档版本高于本程序支持的版本（用户装回了旧版应用）时，[load] 返回默认值并进入只读，[save] 不再覆盖，
 *   以免旧版本抹掉新版本写下的数据；升级回新版后数据仍在。
 * - 内容损坏时返回默认值，原文另存为 `<key>-corrupt` 便于诊断，之后的 [save] 正常覆盖。
 *
 * 日志只记录条目名与版本号，不记录文档内容。
 */
class VersionedStore<T>(
    private val store: DocumentStore,
    private val key: String,
    private val serializer: KSerializer<T>,
    private val currentVersion: Int,
    private val default: () -> T,
    private val migrations: Map<Int, DocumentMigration> = emptyMap(),
    private val logSink: LogSink? = null,
    private val json: Json = StorageJson,
) {
    init {
        requireStorageName(key)
        require(currentVersion >= 1) { "文档版本从 1 开始" }
    }

    /** 最近一次 [load] 遇到了更高版本的文档；此时 [save] 不写入。 */
    var isReadOnly: Boolean = false
        private set

    suspend fun load(): T {
        isReadOnly = false
        val text =
            try {
                store.read(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logSink.warn("读取 $key 失败，使用默认值", e)
                return default()
            } ?: return default()

        val root =
            try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (e: Exception) {
                null
            }
        val version = root?.get(VERSION_FIELD)?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }
        val data = root?.get(DATA_FIELD)
        if (version == null || data == null) return corrupted(text, "缺少版本号或数据")

        if (version > currentVersion) {
            isReadOnly = true
            logSink.warn("$key 的版本 $version 高于本程序支持的 $currentVersion，按默认值运行且不覆盖该文件")
            return default()
        }

        var migrated: JsonElement = data
        for (from in version until currentVersion) {
            val migration = migrations[from] ?: return corrupted(text, "缺少从版本 $from 升级的迁移")
            migrated =
                try {
                    migration(migrated)
                } catch (e: Exception) {
                    return corrupted(text, "从版本 $from 升级失败（${e::class.simpleName}）")
                }
        }
        return try {
            json.decodeFromJsonElement(serializer, migrated)
        } catch (e: Exception) {
            corrupted(text, "数据格式不符（${e::class.simpleName}）")
        }
    }

    suspend fun save(value: T) {
        if (isReadOnly) {
            logSink.warn("$key 由更高版本写入，本次修改不保存")
            return
        }
        val document =
            buildJsonObject {
                put(VERSION_FIELD, currentVersion)
                put(DATA_FIELD, json.encodeToJsonElement(serializer, value))
            }
        store.write(key, json.encodeToString(JsonObject.serializer(), document))
    }

    private suspend fun corrupted(
        text: String,
        reason: String,
    ): T {
        logSink.warn("$key 内容损坏（$reason），使用默认值，原文另存为 $key$CORRUPT_SUFFIX")
        try {
            store.write(key + CORRUPT_SUFFIX, text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logSink.warn("备份损坏的 $key 失败", e)
        }
        return default()
    }

    private companion object {
        const val VERSION_FIELD = "version"
        const val DATA_FIELD = "data"
        const val CORRUPT_SUFFIX = "-corrupt"
    }
}

@OptIn(ExperimentalTime::class)
internal fun LogSink?.warn(
    message: String,
    throwable: Throwable? = null,
) {
    this ?: return
    write(LogRecord(Clock.System.now().toEpochMilliseconds(), LogLevel.WARN, STORAGE_LOG_TAG, message, throwable))
}

internal const val STORAGE_LOG_TAG = "storage"
