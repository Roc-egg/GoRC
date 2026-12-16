package com.go.rc.core.storage

/** 测试用的内存文档存储。 */
class InMemoryDocumentStore : DocumentStore {
    val documents = mutableMapOf<String, String>()

    override suspend fun read(key: String): String? = documents[key]

    override suspend fun write(
        key: String,
        value: String,
    ) {
        documents[key] = value
    }

    override suspend fun delete(key: String) {
        documents.remove(key)
    }
}
