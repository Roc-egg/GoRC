package com.go.rc.core.storage

/**
 * 本机多开（桌面的 `gorc.profile`，见 docs/02 §8）时给安全存储条目加前缀：macOS 钥匙串的服务名是固定的，
 * 不加前缀时两个实例会读到同一份设备身份私钥，在服务器上就成了同一台设备。
 *
 * 只做命名隔离，不改变保护方式；条目仍由 [delegate] 按平台方式加密保存。
 */
class ProfileSecretStore(
    private val delegate: SecretStore,
    profile: String,
) : SecretStore {
    private val prefix: String

    init {
        require(ProfileNamePattern.matches(profile)) { "配置名不合法：$profile" }
        prefix = "$profile."
    }

    override suspend fun get(name: String): ByteArray? = delegate.get(prefixed(name))

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = delegate.put(prefixed(name), value)

    override suspend fun delete(name: String) = delegate.delete(prefixed(name))

    private fun prefixed(name: String): String {
        requireStorageName(name)
        return prefix + name
    }

    companion object {
        /** 配置名：1～16 位小写字母或数字，加前缀后条目名仍满足存储命名规则。 */
        val ProfileNamePattern = Regex("[a-z0-9]{1,16}")
    }
}
