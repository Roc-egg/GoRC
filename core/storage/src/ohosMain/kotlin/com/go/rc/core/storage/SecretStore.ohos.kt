package com.go.rc.core.storage

/**
 * 鸿蒙的安全存储（Asset Store Kit / HUKS）由 core:engine 经原生引擎实现，见 B1；在此之前一律不可用。
 */
actual fun platformSecretStore(directories: AppDirectories?): SecretStore = UnavailableSecretStore

private object UnavailableSecretStore : SecretStore {
    override suspend fun get(name: String): ByteArray? = unavailable()

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = unavailable()

    override suspend fun delete(name: String) = unavailable()

    private fun unavailable(): Nothing = throw UnsupportedOperationException("鸿蒙安全存储由 core:engine 实现，见 B1")
}
