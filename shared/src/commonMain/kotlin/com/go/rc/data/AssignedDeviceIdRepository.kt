package com.go.rc.data

import com.go.rc.core.log.LogSink
import com.go.rc.core.model.DeviceId
import com.go.rc.core.signal.DeviceIdStore
import com.go.rc.core.storage.DocumentStore
import com.go.rc.core.storage.VersionedStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * 各信令服务器分配给本机的设备码，存文档 `signal-device-ids`（版本 1）：键为服务器地址，值为设备码。
 *
 * 设备码由服务器按身份公钥分配（docs/03 §4.2），换服务器会得到另一个号码，所以按服务器分开记，
 * 离线时首页显示的始终是当前服务器上的号码。
 */
internal class AssignedDeviceIdRepository(
    documents: DocumentStore,
    logSink: LogSink?,
) : DeviceIdStore {
    private val store =
        VersionedStore(
            store = documents,
            key = KEY,
            serializer = MapSerializer(String.serializer(), DeviceId.serializer()),
            currentVersion = 1,
            default = { emptyMap() },
            logSink = logSink,
        )

    override suspend fun load(serverKey: String): DeviceId? = store.load()[serverKey]

    override suspend fun save(
        serverKey: String,
        deviceId: DeviceId,
    ) {
        val current = store.load()
        if (current[serverKey] != deviceId) store.save(current + (serverKey to deviceId))
    }

    companion object {
        const val KEY = "signal-device-ids"
    }
}
