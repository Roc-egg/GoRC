package com.go.rc.server

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * 设备登记（docs/02 §7.3）：身份公钥 ↔ 设备码一对一绑定，同一公钥再次登记得到同一设备码。
 *
 * 只保存公钥、平台、版本与最近一次在线时间；不保存 IP 与会话记录（docs/03 §11）。
 */
internal class DeviceRegistry(
    path: String,
    private val random: SecureRandom = SecureRandom(),
) : AutoCloseable {
    // SQLite 单写者：一个连接加对象锁足够，登记只发生在认证时，不在转发热路径上。
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$path")

    init {
        connection.createStatement().use { statement ->
            if (path != ":memory:") {
                statement.execute("PRAGMA journal_mode=WAL")
                statement.execute("PRAGMA synchronous=NORMAL")
            }
            statement.execute("PRAGMA busy_timeout=5000")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS devices (
                    device_id    TEXT PRIMARY KEY,
                    public_key   BLOB NOT NULL UNIQUE,
                    platform     TEXT NOT NULL,
                    app_version  TEXT NOT NULL,
                    created_at   INTEGER NOT NULL,
                    last_seen_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    /** 登记结果；[isNew] 表示本次新分配了设备码。 */
    data class Registration(
        val deviceId: DeviceId,
        val isNew: Boolean,
    )

    /** 按公钥登记：已登记的返回原设备码并更新平台、版本与在线时间；否则分配新设备码。 */
    @Synchronized
    fun register(
        publicKey: ByteArray,
        platform: DevicePlatform,
        appVersion: String,
        nowMillis: Long,
    ): Registration {
        connection.prepareStatement("SELECT device_id FROM devices WHERE public_key = ?").use { query ->
            query.setBytes(1, publicKey)
            query.executeQuery().use { rows ->
                if (rows.next()) {
                    val existing = DeviceId.parse(rows.getString(1)) ?: error("数据库中有非法设备码")
                    connection
                        .prepareStatement("UPDATE devices SET platform = ?, app_version = ?, last_seen_at = ? WHERE device_id = ?")
                        .use { update ->
                            update.setString(1, platform.name)
                            update.setString(2, appVersion.take(MAX_VERSION_LENGTH))
                            update.setLong(3, nowMillis)
                            update.setString(4, existing.value)
                            update.executeUpdate()
                        }
                    return Registration(existing, isNew = false)
                }
            }
        }
        repeat(MAX_ALLOCATION_ATTEMPTS) {
            val candidate = randomDeviceId()
            try {
                connection
                    .prepareStatement(
                        "INSERT INTO devices (device_id, public_key, platform, app_version, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?)",
                    ).use { insert ->
                        insert.setString(1, candidate.value)
                        insert.setBytes(2, publicKey)
                        insert.setString(3, platform.name)
                        insert.setString(4, appVersion.take(MAX_VERSION_LENGTH))
                        insert.setLong(5, nowMillis)
                        insert.setLong(6, nowMillis)
                        insert.executeUpdate()
                    }
                return Registration(candidate, isNew = true)
            } catch (e: SQLException) {
                // 设备码撞号时换一个重试；公钥冲突不会发生（上面已查过且整个方法持锁）。
                if (e.message?.contains("UNIQUE", ignoreCase = true) != true) throw e
            }
        }
        error("连续 $MAX_ALLOCATION_ATTEMPTS 次分配设备码都撞号，号段可能需要扩容（DeviceId 支持 9–12 位）")
    }

    /** 已登记设备的身份公钥。 */
    @Synchronized
    fun publicKeyOf(deviceId: DeviceId): ByteArray? =
        connection.prepareStatement("SELECT public_key FROM devices WHERE device_id = ?").use { query ->
            query.setString(1, deviceId.value)
            query.executeQuery().use { rows -> if (rows.next()) rows.getBytes(1) else null }
        }

    /** 记录最近一次在线时间（只保留最近一次，docs/03 §11）。 */
    @Synchronized
    fun touch(
        deviceId: DeviceId,
        nowMillis: Long,
    ) {
        connection.prepareStatement("UPDATE devices SET last_seen_at = ? WHERE device_id = ?").use { update ->
            update.setLong(1, nowMillis)
            update.setString(2, deviceId.value)
            update.executeUpdate()
        }
    }

    @Synchronized
    fun count(): Int = connection.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM devices").use { rows -> rows.getInt(1) } }

    @Synchronized
    override fun close() {
        connection.close()
    }

    /** 8 位随机主体（首位 1–9）+ Luhn 校验位（docs/03 §4.2）。 */
    private fun randomDeviceId(): DeviceId {
        val body = StringBuilder().append('1' + random.nextInt(9))
        repeat(DeviceId.MIN_LENGTH - 2) { body.append('0' + random.nextInt(10)) }
        return DeviceId.fromBody(body.toString())
    }

    private companion object {
        const val MAX_ALLOCATION_ATTEMPTS = 20
        const val MAX_VERSION_LENGTH = 32
    }
}
