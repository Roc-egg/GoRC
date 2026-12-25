package com.go.rc

import com.go.rc.core.log.Log
import com.go.rc.core.rtc.SessionUnlock
import com.go.rc.core.rtc.UnlockResult
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SecretStoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 自动解锁现在的状态（设置里显示）。 */
enum class AutoUnlockState {
    OFF,
    ON,

    /** 上次输入的密码不对，已经停用：多半是改过登录密码，要重新输入。 */
    REJECTED,
}

/**
 * 自动解锁（docs/03 §8、ADR-035）：信任的设备连上时本机锁着，就用保存的登录密码解开。
 *
 * 密码只存在本机的系统安全存储里，不发给对方、不写日志。只对信任的设备生效：临时密码可能被旁人看到，不能因此就进得了
 * 锁着的电脑。密码不对时立即删掉、不再试——反复输错会让系统锁定账户。
 */
internal class AutoUnlock(
    private val system: SessionUnlock,
    private val secrets: SecretStore,
    /** 这台设备（身份公钥）是不是本机信任的。 */
    private val trusted: suspend (publicKey: String) -> Boolean,
    scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(AutoUnlockState.OFF)
    val state: StateFlow<AutoUnlockState> = mutableState.asStateFlow()

    private val loading = scope.launch { if (password() != null) mutableState.value = AutoUnlockState.ON }

    /** 验证并保存登录密码；密码不对返回 false，存不下来或查不了返回 null。 */
    suspend fun enable(password: String): Boolean? {
        val bytes = password.encodeToByteArray()
        try {
            val correct = io { system.checkPassword(bytes) } ?: return null
            if (!correct) return false
            secrets.put(SECRET_NAME, bytes)
            mutableState.value = AutoUnlockState.ON
            return true
        } catch (e: SecretStoreException) {
            Log.w(LOG_TAG, e) { "登录密码没有保存成功" }
            return null
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun disable() = forget(AutoUnlockState.OFF)

    /**
     * 会话开始、盖隐私屏之前调用：本机锁着、对方是信任的设备时点亮屏幕并返回 true，之后要调用 [unlock]。
     * 先点亮是为了让隐私屏能在解锁之前盖好，桌面不会露出来。
     */
    suspend fun prepare(controllerKey: String): Boolean {
        loading.join()
        if (state.value != AutoUnlockState.ON || !io { system.isLocked() }) return false
        if (!trusted(controllerKey)) {
            Log.i(LOG_TAG) { "本机锁着，对方不是信任的设备，不自动解锁" }
            return false
        }
        return io { system.wake() }
    }

    suspend fun unlock() {
        val password = password() ?: return
        val result =
            try {
                io { system.unlock(password) }
            } finally {
                password.fill(0)
            }
        if (result == UnlockResult.WRONG_PASSWORD) forget(AutoUnlockState.REJECTED)
    }

    private suspend fun forget(next: AutoUnlockState) {
        // 删不掉也先停用：这次运行期间不会再用它。
        mutableState.value = next
        try {
            secrets.delete(SECRET_NAME)
        } catch (e: SecretStoreException) {
            Log.w(LOG_TAG, e) { "保存的登录密码没有删除成功" }
        }
    }

    private suspend fun password(): ByteArray? =
        try {
            secrets.get(SECRET_NAME)
        } catch (e: SecretStoreException) {
            Log.w(LOG_TAG, e) { "读不出保存的登录密码" }
            null
        }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.Default) { block() }

    companion object {
        const val SECRET_NAME = "login-password"
        private const val LOG_TAG = "unlock"
    }
}
