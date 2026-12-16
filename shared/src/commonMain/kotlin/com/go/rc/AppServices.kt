package com.go.rc

import com.go.rc.core.engine.EngineException
import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.GORC_ERR_NOT_SUPPORTED
import com.go.rc.core.engine.NativeEngine
import com.go.rc.core.log.ConsoleLogSink
import com.go.rc.core.log.Log
import com.go.rc.core.log.LogSink
import com.go.rc.core.storage.RollingFileLogSink
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.RecentConnectionsRepository
import com.go.rc.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

/** 连接自检（设置 → 关于 → 网络诊断，docs/01 §8.5）的结果。 */
internal sealed interface SelfTestResult {
    data class Passed(
        val elapsedMillis: Int,
    ) : SelfTestResult

    /** [code] 为 engine.h 的 `GORC_ERR_*`；详细原因只写日志，界面按错误码显示本地化文案。 */
    data class Failed(
        val code: Int,
    ) : SelfTestResult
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

    private val engineLoad: Pair<NativeEngine?, EngineStatus> = loadEngine()
    private val nativeEngine: NativeEngine? = engineLoad.first
    val engine: EngineStatus = engineLoad.second

    private val documents = platformDocumentStore(environment.directories)
    private val secrets = platformSecretStore(environment.directories)

    val settings = SettingsRepository(documents, secrets, toLog)
    val recentConnections = RecentConnectionsRepository(documents, toLog)

    fun close() {
        fileLog?.let(Log::removeSink)
        Log.removeSink(ConsoleLogSink)
        fileLog?.close()
    }

    /**
     * 连接自检：引擎在 127.0.0.1 上建立一条 DTLS 加密的数据通道并回显一条消息，不访问网络。
     * 回环最长阻塞 10 秒，放在后台线程执行。
     */
    suspend fun runConnectionSelfTest(): SelfTestResult {
        val engine = nativeEngine ?: return SelfTestResult.Failed(GORC_ERR_NOT_SUPPORTED)
        return withContext(Dispatchers.Default) {
            try {
                SelfTestResult.Passed(engine.datachannelLoopback(timeoutMillis = 10_000))
            } catch (e: EngineException) {
                Log.w(LOG_TAG, e) { "连接自检失败" }
                SelfTestResult.Failed(e.code)
            }
        }
    }

    private fun loadEngine(): Pair<NativeEngine?, EngineStatus> =
        try {
            val loaded = Engines.load()
            if (loaded == null) {
                null to EngineStatus.NotApplicable
            } else {
                Log.i(LOG_TAG) { "原生引擎 ${loaded.version} 已加载" }
                loaded to EngineStatus.Loaded(loaded.version)
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, e) { "原生引擎不可用" }
            null to EngineStatus.Unavailable
        }

    private companion object {
        const val LOG_TAG = "app"
    }
}
