package com.go.rc

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.go.rc.core.storage.AppDirectories
import com.go.rc.core.storage.platformSecretStore
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** AndroidKeyStore 包装密钥的安全存储只能在设备上验证（主机 JVM 没有 AndroidKeyStore）。 */
@RunWith(AndroidJUnit4::class)
class SecretStoreInstrumentedTest {
    @Test
    fun keystoreSecretStoreRoundTrip() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val store = platformSecretStore(AppDirectories(context.filesDir.absolutePath, context.cacheDir.absolutePath))
            val name = "test.instrumented"
            store.delete(name)
            assertNull(store.get(name), "删除后应当读不到")
            store.put(name, byteArrayOf(1, 2, 3))
            assertContentEquals(byteArrayOf(1, 2, 3), store.get(name), "读回的内容与写入不一致")
            store.put(name, byteArrayOf(9))
            assertContentEquals(byteArrayOf(9), store.get(name), "覆盖写入后应读到新值")
            store.delete(name)
            assertNull(store.get(name), "删除后应当读不到")
        }
}
