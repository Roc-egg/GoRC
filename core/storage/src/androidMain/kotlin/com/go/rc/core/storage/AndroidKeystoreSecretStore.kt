package com.go.rc.core.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual fun platformSecretStore(directories: AppDirectories?): SecretStore {
    requireNotNull(directories) { "Android 安全存储需要应用私有目录" }
    return AndroidKeystoreSecretStore(File(directories.dataDir, "secrets"))
}

/**
 * Android 安全存储：AndroidKeyStore 中生成不可导出的 AES-256-GCM 包装密钥，机密用它加密后存为
 * `<dataDir>/secrets/<name>.bin`（docs/03 §4.1）。
 *
 * 密文文件格式：`[格式版本 1][IV 长度][IV][密文 ‖ 认证标签]`，附加认证数据绑定条目名。
 * 应用关闭了备份（`android:allowBackup="false"`），密文不会被恢复到没有对应包装密钥的设备上。
 */
internal class AndroidKeystoreSecretStore(
    private val directory: File,
) : SecretStore {
    private val mutex = Mutex()

    override suspend fun get(name: String): ByteArray? =
        locked(name) {
            val file = fileFor(name)
            if (!file.exists()) return@locked null
            val bytes = file.readBytes()
            val ivLength = bytes.getOrNull(1)?.toInt() ?: 0
            if (bytes.size < 2 + ivLength || bytes[0] != FORMAT_VERSION || ivLength == 0) {
                throw SecretStoreException("安全存储条目 $name 格式无法识别")
            }
            val key = loadKey() ?: throw SecretStoreException("包装密钥不存在，无法解密 $name")
            val cipher = Cipher.getInstance(TRANSFORMATION)
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 2, ivLength))
                cipher.updateAAD(secretAssociatedData(name))
                cipher.doFinal(bytes, 2 + ivLength, bytes.size - 2 - ivLength)
            } catch (e: GeneralSecurityException) {
                throw SecretStoreException("解密 $name 失败（${e::class.simpleName}）", e)
            }
        }

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = locked(name) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val encrypted =
            try {
                cipher.init(Cipher.ENCRYPT_MODE, loadKey() ?: generateKey())
                cipher.updateAAD(secretAssociatedData(name))
                cipher.doFinal(value)
            } catch (e: GeneralSecurityException) {
                throw SecretStoreException("加密 $name 失败（${e::class.simpleName}）", e)
            }
        val iv = cipher.iv
        val file = fileFor(name)
        directory.mkdirs()
        // 先写临时文件再改名，进程中途被杀时旧密文保持完整。
        val temp = File(directory, file.name + TEMP_SUFFIX)
        temp.writeBytes(byteArrayOf(FORMAT_VERSION, iv.size.toByte()) + iv + encrypted)
        if (!temp.renameTo(file)) throw SecretStoreException("保存 $name 失败")
    }

    override suspend fun delete(name: String) =
        locked(name) {
            fileFor(name).delete()
            Unit
        }

    private fun fileFor(name: String): File = File(directory, "$name.bin")

    private fun loadKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as SecretKey?
    }

    private fun generateKey(): SecretKey {
        val spec =
            KeyGenParameterSpec
                .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(spec)
            generateKey()
        }
    }

    private suspend fun <T> locked(
        name: String,
        block: () -> T,
    ): T {
        requireStorageName(name)
        return mutex.withLock { withContext(Dispatchers.IO) { block() } }
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "gorc.secret.wrap"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
        const val FORMAT_VERSION: Byte = 1
    }
}
