package com.go.rc

import com.go.rc.core.storage.RollingFileLogSink
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.RecentConnectionsRepository
import com.go.rc.data.SettingsRepository

/**
 * 按运行环境装配的数据层：文档存储、安全存储、滚动日志与各仓库。每次 [App] 进入组合时创建一份，离开时 [close]。
 */
internal class AppServices(
    environment: AppEnvironment,
) {
    /** 有应用目录的平台写本地滚动日志（docs/02 §8）；浏览器不写文件。 */
    val logSink: RollingFileLogSink? = environment.directories?.let { RollingFileLogSink(it.logDir) }

    private val documents = platformDocumentStore(environment.directories)
    private val secrets = platformSecretStore(environment.directories)

    val settings = SettingsRepository(documents, secrets, logSink)
    val recentConnections = RecentConnectionsRepository(documents, logSink)

    fun close() {
        logSink?.close()
    }
}
