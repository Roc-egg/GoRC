package com.go.rc.core.storage

/**
 * 桌面（Windows DPAPI / macOS Keychain）的安全存储由 core:engine 经原生引擎实现，见 B1；在此之前一律不可用。
 */
actual fun platformSecretStore(directories: AppDirectories?): SecretStore = UnavailableSecretStore

private object UnavailableSecretStore : SecretStore {
    override suspend fun get(name: String): ByteArray? = unavailable()

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = unavailable()

    override suspend fun delete(name: String) = unavailable()

    private fun unavailable(): Nothing = throw UnsupportedOperationException("桌面安全存储由 core:engine 实现，见 B1")
}
