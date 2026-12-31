package com.go.rc

import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.log.Log
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SecretStoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 本机的固定密码（ADR-046）：只保存 SPAKE2+ 验证值，整份放在系统安全存储里；密码本身用完就清零，忘了只能重设。
 */
internal class PermanentPassword(
    private val crypto: CryptoProvider,
    private val secrets: SecretStore,
    scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private var verifier: PasswordVerifier? = null
    private val mutableIsSet = MutableStateFlow(false)
    val isSet: StateFlow<Boolean> = mutableIsSet.asStateFlow()

    private val loading = scope.launch { mutex.withLock { replace(load()) } }

    /** 被控端握手取用的验证值；没有设为 null。 */
    fun currentVerifier(): PasswordVerifier? = verifier

    /** 设置或更改，立即生效；没有存下来返回 false，原来的密码不变。密码要先经 [AccessPassword.validatePermanent] 检查过。 */
    suspend fun set(password: String): Boolean {
        require(AccessPassword.validatePermanent(password) == null) { "固定密码不符合要求" }
        loading.join()
        // Argon2id 要算几十毫秒。
        return withContext(Dispatchers.Default) {
            val bytes = AccessPassword.toBytes(password)
            val record =
                try {
                    Spake2Plus.register(crypto, bytes)
                } finally {
                    bytes.fill(0)
                }
            val stored = record.encode()
            mutex.withLock {
                try {
                    secrets.put(SECRET_NAME, stored)
                    replace(record)
                    true
                } catch (e: SecretStoreException) {
                    Log.w(LOG_TAG, e) { "固定密码没有保存成功" }
                    record.destroy()
                    false
                } finally {
                    stored.fill(0)
                }
            }
        }
    }

    /** 移除；没有删掉时返回 false，但这次运行期间已经不能再用它连接。 */
    suspend fun remove(): Boolean {
        loading.join()
        return mutex.withLock {
            replace(null)
            try {
                secrets.delete(SECRET_NAME)
                true
            } catch (e: SecretStoreException) {
                Log.w(LOG_TAG, e) { "固定密码没有删除成功" }
                false
            }
        }
    }

    private fun replace(next: PasswordVerifier?) {
        val previous = verifier
        verifier = next
        mutableIsSet.value = next != null
        previous?.destroy()
    }

    private suspend fun load(): PasswordVerifier? {
        val stored =
            try {
                secrets.get(SECRET_NAME)
            } catch (e: SecretStoreException) {
                Log.w(LOG_TAG, e) { "读不出固定密码" }
                null
            } ?: return null
        return try {
            PasswordVerifier.decode(stored).also { if (it == null) Log.w(LOG_TAG) { "固定密码的格式不对，要重新设置" } }
        } finally {
            stored.fill(0)
        }
    }

    companion object {
        const val SECRET_NAME = "permanent-password"
        private const val LOG_TAG = "password"
    }
}
