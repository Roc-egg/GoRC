package com.go.rc.core.storage

import com.go.rc.core.engine.EngineException
import com.go.rc.core.engine.EngineUnavailableException
import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.NativeEngine
import kotlinx.coroutines.withContext

/**
 * 桌面与鸿蒙：安全存储由原生引擎调用 macOS 钥匙串、Windows DPAPI、Linux 钥匙环、鸿蒙 Asset Store Kit（engine.h `gorc_secret_*`）。
 *
 * Windows 的 DPAPI 只加解密，密文由引擎写在 `<dataDir>/secrets/`，所以把应用数据目录交给引擎；
 * Linux 在那里存共享屏幕的授权凭据（ADR-036），其他平台忽略该目录。
 * 引擎加载失败时返回的存储在使用时抛 [SecretStoreException]，调用方（如设置页）照常降级。
 */
actual fun platformSecretStore(directories: AppDirectories?): SecretStore {
    val engine =
        try {
            Engines.load()
        } catch (e: EngineUnavailableException) {
            return UnavailableSecretStore("原生引擎不可用：${e.message}")
        } ?: return UnavailableSecretStore("当前平台没有原生引擎")
    if (directories != null) {
        try {
            engine.secretSetDirectory(directories.dataDir)
        } catch (e: EngineException) {
            return UnavailableSecretStore("无法设置安全存储目录（${e.code}）")
        }
    }
    return EngineSecretStore(engine)
}

internal class EngineSecretStore(
    private val engine: NativeEngine,
) : SecretStore {
    override suspend fun get(name: String): ByteArray? = call(name) { engine.secretGet(name) }

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = call(name) { engine.secretPut(name, value) }

    override suspend fun delete(name: String) = call(name) { engine.secretDelete(name) }

    // 钥匙串与 DPAPI 可能访问磁盘或等待系统服务，不在调用方线程上执行。
    private suspend fun <T> call(
        name: String,
        block: () -> T,
    ): T {
        requireStorageName(name)
        return withContext(storageIoDispatcher) {
            try {
                block()
            } catch (e: EngineException) {
                throw SecretStoreException("安全存储条目 $name 操作失败（${e.code}）", e)
            }
        }
    }
}

private class UnavailableSecretStore(
    private val reason: String,
) : SecretStore {
    override suspend fun get(name: String): ByteArray? = unavailable()

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = unavailable()

    override suspend fun delete(name: String) = unavailable()

    private fun unavailable(): Nothing = throw SecretStoreException("安全存储不可用：$reason")
}
