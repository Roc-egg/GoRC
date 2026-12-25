package com.go.rc.core.storage

import com.go.rc.core.engine.EngineException
import com.go.rc.core.engine.GORC_ERR_UNAVAILABLE
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * 桌面安全存储经原生引擎的往返测试：macOS 写登录钥匙串，Windows 写 DPAPI 密文文件，Linux 写钥匙环。
 * 本机未构建引擎时跳过（CI 用 -Pgorc.engine.tests=required 强制）；钥匙串被锁等系统存储不可用时也跳过。
 */
class EngineSecretStoreTest {
    @Test
    fun engineSecretStoreRoundTrip() =
        runTest {
            if (!engineAvailable()) return@runTest
            val directory = createTempDirectory("gorc-secret").toFile()
            val store = platformSecretStore(AppDirectories(directory.path, File(directory, "cache").path))
            val name = "test.engine-secret"
            try {
                store.delete(name)
            } catch (e: SecretStoreException) {
                if ((e.cause as? EngineException)?.code == GORC_ERR_UNAVAILABLE) {
                    println("跳过：系统安全存储不可用（${e.message}）")
                    return@runTest
                }
                throw e
            }
            try {
                assertNull(store.get(name), "删除后应当读不到")
                store.put(name, byteArrayOf(1, 2, 3, 0, -1))
                assertContentEquals(byteArrayOf(1, 2, 3, 0, -1), store.get(name), "读回的内容与写入不一致")
                store.put(name, byteArrayOf(42))
                assertContentEquals(byteArrayOf(42), store.get(name), "覆盖写入后应读到新值")
            } finally {
                store.delete(name)
                directory.deleteRecursively()
            }
            assertNull(store.get(name), "删除后应当读不到")
        }

    @Test
    fun rejectsNamesThatCouldEscapeTheDirectory() =
        runTest {
            if (!engineAvailable()) return@runTest
            val store = platformSecretStore(null)
            assertFailsWith<IllegalArgumentException>("条目名含路径字符时应当拒绝") { store.put("../x", byteArrayOf(1)) }
        }

    private fun engineAvailable(): Boolean {
        val path = System.getProperty("gorc.engine.library").orEmpty()
        if (path.isNotEmpty() && File(path).isFile) return true
        if (System.getProperty("gorc.engine.required").toBoolean()) fail("要求运行引擎测试，但找不到 $path")
        println("跳过：本机未构建原生引擎（$path）")
        return false
    }
}
