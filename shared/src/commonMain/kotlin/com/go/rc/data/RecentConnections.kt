package com.go.rc.data

import com.go.rc.core.log.LogSink
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.DocumentStore
import com.go.rc.core.storage.VersionedStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** 一条最近连接记录（docs/01 §8.3）：名称、设备码、上次链路与时间。 */
@Serializable
data class RecentConnection(
    /** 对方设备名；对方未提供时为空，界面改显示设备码。 */
    val name: String,
    val deviceId: DeviceId,
    val lastPath: ConnectionPath,
    /** 上次连接成功的时间，Unix 毫秒。 */
    val lastConnectedAtMillis: Long,
    /** 对方的平台，用来选图标；早期记录没有。 */
    val platform: DevicePlatform? = null,
)

/**
 * 最近连接列表，按时间从新到旧，同一设备只保留一条，最多 [MAX_ENTRIES] 条，存文档 `recent-connections`（版本 1）。
 *
 * 主控端连上（知道走的是哪种链路）后由界面调用 [record]；只记知道设备码的，局域网里没有设备码的设备认不出下次是不是同一台。
 */
internal class RecentConnectionsRepository(
    documents: DocumentStore,
    logSink: LogSink?,
) {
    private val store =
        VersionedStore(
            store = documents,
            key = KEY,
            serializer = ListSerializer(RecentConnection.serializer()),
            currentVersion = 1,
            default = { emptyList() },
            logSink = logSink,
        )

    suspend fun load(): List<RecentConnection> = store.load().sortedByDescending { it.lastConnectedAtMillis }.take(MAX_ENTRIES)

    /** 记录一次成功的连接并返回更新后的列表。 */
    suspend fun record(connection: RecentConnection): List<RecentConnection> {
        val updated = (listOf(connection) + load().filterNot { it.deviceId == connection.deviceId }).take(MAX_ENTRIES)
        store.save(updated)
        return updated
    }

    suspend fun remove(deviceId: DeviceId): List<RecentConnection> {
        val updated = load().filterNot { it.deviceId == deviceId }
        store.save(updated)
        return updated
    }

    companion object {
        const val KEY = "recent-connections"

        /** docs/01 §8.3：最近 50 条。 */
        const val MAX_ENTRIES = 50
    }
}
