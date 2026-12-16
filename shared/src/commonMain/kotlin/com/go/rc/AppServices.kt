package com.go.rc

import com.go.rc.core.engine.Engines
import com.go.rc.core.log.ConsoleLogSink
import com.go.rc.core.log.Log
import com.go.rc.core.log.LogSink
import com.go.rc.core.storage.RollingFileLogSink
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.RecentConnectionsRepository
import com.go.rc.data.SettingsRepository

/** 原生引擎的加载结果，供设置页“关于”显示，也便于一眼看出安装包是否带上了引擎。 */
internal sealed interface EngineStatus {
    /** 浏览器没有原生引擎（传输走 RTCPeerConnection）。 */
    data object NotApplicable : EngineStatus

    data class Loaded(
        val version: String,
    ) : EngineStatus

    /** 安装包缺少引擎或版本不匹配：远程连接不可用。 */
    data object Unavailable : EngineStatus
}

/**
 * 按运行环境装配的数据层：日志、原生引擎、文档存储、安全存储与各仓库。每次 [App] 进入组合时创建一份，离开时 [close]。
 */
internal class AppServices(
    environment: AppEnvironment,
) {
    /** 有应用目录的平台写本地滚动日志（docs/02 §8）；浏览器不写文件。 */
    private val fileLog: RollingFileLogSink? = environment.directories?.let { RollingFileLogSink(it.logDir) }

    init {
        // 全局日志：控制台 + 滚动文件（docs/05 §6.1）。引擎日志经 core:engine 也汇到这里。
        Log.addSink(ConsoleLogSink)
        fileLog?.let(Log::addSink)
    }

    /** 仓库通过注入的 LogSink 写告警（便于测试），在应用里统一转给 [Log]。 */
    private val toLog = LogSink { record -> Log.log(record.level, record.tag, record.message, record.throwable) }

    val engine: EngineStatus = loadEngine()

    private val documents = platformDocumentStore(environment.directories)
    private val secrets = platformSecretStore(environment.directories)

    val settings = SettingsRepository(documents, secrets, toLog)
    val recentConnections = RecentConnectionsRepository(documents, toLog)

    fun close() {
        fileLog?.let(Log::removeSink)
        Log.removeSink(ConsoleLogSink)
        fileLog?.close()
    }

    private fun loadEngine(): EngineStatus =
        try {
            Engines.load()?.let { engine ->
                Log.i(LOG_TAG) { "原生引擎 ${engine.version} 已加载" }
                EngineStatus.Loaded(engine.version)
            } ?: EngineStatus.NotApplicable
        } catch (e: Exception) {
            Log.e(LOG_TAG, e) { "原生引擎不可用" }
            EngineStatus.Unavailable
        }

    private companion object {
        const val LOG_TAG = "app"
    }
}
