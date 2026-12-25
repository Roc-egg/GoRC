package com.go.rc.core.storage

/**
 * 平台安全存储（docs/03 §4.1、docs/02 §8）：按名字保存小段机密字节，例如自建中继的密码、设备身份私钥的包装密文。
 *
 * | 平台 | 保护方式 |
 * |---|---|
 * | Android | AndroidKeyStore 中不可导出的 AES-256-GCM 包装密钥加密，密文在应用私有目录 |
 * | iOS | Keychain 通用密码项（`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`） |
 * | Web | IndexedDB 中不可导出的 WebCrypto AES-GCM 密钥加密，密文也在 IndexedDB |
 * | 桌面、鸿蒙 | 原生引擎调用 Keychain / DPAPI / libsecret / Asset Store Kit（core:engine，B1） |
 *
 * 实现不得把值写进日志或异常信息；条目名不是机密，可以出现在异常信息里。
 * 包装密钥丢失（如用户清除了系统凭据）时读取抛出 [SecretStoreException]，由调用方决定重新生成还是提示用户。
 */
interface SecretStore {
    /** 读取条目；不存在时返回 null。 */
    suspend fun get(name: String): ByteArray?

    /** 写入或替换条目。 */
    suspend fun put(
        name: String,
        value: ByteArray,
    )

    /** 删除条目；不存在时什么也不做。 */
    suspend fun delete(name: String)
}

/** 安全存储操作失败。消息只含条目名与平台错误码，不含机密内容。 */
class SecretStoreException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 当前平台的安全存储。[directories] 供需要在应用目录保存密文的平台（Android）使用；其余平台忽略。
 */
expect fun platformSecretStore(directories: AppDirectories?): SecretStore

/** 绑定到条目名的附加认证数据：把 A 条目的密文拷到 B 条目名下无法解密。 */
internal fun secretAssociatedData(name: String): ByteArray = "gorc-secret-v1:$name".encodeToByteArray()
