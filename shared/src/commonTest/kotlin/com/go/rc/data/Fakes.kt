package com.go.rc.data

import com.go.rc.core.storage.DocumentStore
import com.go.rc.core.storage.SecretStore

/** 内存文档存储，记录写入次数。 */
class FakeDocumentStore : DocumentStore {
    val documents = mutableMapOf<String, String>()
    var writes = 0

    override suspend fun read(key: String): String? = documents[key]

    override suspend fun write(
        key: String,
        value: String,
    ) {
        writes++
        documents[key] = value
    }

    override suspend fun delete(key: String) {
        documents.remove(key)
    }
}

/** 内存安全存储；[available] 为 false 时模拟桌面占位实现或浏览器隐私模式。 */
class FakeSecretStore(
    var available: Boolean = true,
) : SecretStore {
    val entries = mutableMapOf<String, ByteArray>()

    override suspend fun get(name: String): ByteArray? = check().let { entries[name] }

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) {
        check()
        entries[name] = value
    }

    override suspend fun delete(name: String) {
        check()
        entries.remove(name)
    }

    private fun check() {
        if (!available) throw UnsupportedOperationException("安全存储不可用")
    }
}
