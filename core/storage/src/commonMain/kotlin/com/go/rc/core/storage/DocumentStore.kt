package com.go.rc.core.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString

/**
 * 按名字存取的字符串文档（设置、最近连接等 JSON），docs/02 §8。
 *
 * 只保存非敏感数据；密码、密钥一律放 [SecretStore]。结构化读写与版本迁移见 [VersionedStore]。
 */
interface DocumentStore {
    /** 读取文档；不存在时返回 null。 */
    suspend fun read(key: String): String?

    /** 整体替换文档。实现必须保证读者只会看到旧内容或新内容，不会看到写了一半的内容。 */
    suspend fun write(
        key: String,
        value: String,
    )

    /** 删除文档；不存在时什么也不做。 */
    suspend fun delete(key: String)
}

/**
 * 当前平台的文档存储：有应用目录时存为 `<dataDir>/store/<key>.json`，浏览器（[directories] 为 null）用 IndexedDB。
 */
fun platformDocumentStore(directories: AppDirectories?): DocumentStore =
    if (directories != null) {
        FileDocumentStore(Path(directories.dataDir, "store").toString())
    } else {
        browserDocumentStore()
    }

/** 浏览器端的文档存储；非浏览器平台必须提供 [AppDirectories]，调用即为编程错误。 */
internal expect fun browserDocumentStore(): DocumentStore

/** 阻塞式文件读写使用的调度器：JVM 与原生平台为 Dispatchers.IO，浏览器为 Dispatchers.Default。 */
internal expect val storageIoDispatcher: CoroutineDispatcher

/**
 * 以文件保存文档：每个 key 一个 `<key>.json`。
 *
 * 写入先写 `<key>.json.tmp` 再原子改名覆盖，进程在写入中途被杀时旧文件保持完整；残留的临时文件会在下次写入时被覆盖。
 * 同一实例内的读写串行执行；不支持多个进程同时写同一目录（各平台宿主都是单进程）。
 */
class FileDocumentStore(
    directory: String,
) : DocumentStore {
    private val directory = Path(directory)
    private val mutex = Mutex()

    override suspend fun read(key: String): String? =
        io {
            val file = fileFor(key)
            if (SystemFileSystem.exists(file)) {
                SystemFileSystem.source(file).buffered().use { it.readString() }
            } else {
                null
            }
        }

    override suspend fun write(
        key: String,
        value: String,
    ) = io {
        val file = fileFor(key)
        val temp = Path(directory, file.name + TEMP_SUFFIX)
        SystemFileSystem.createDirectories(directory)
        SystemFileSystem.sink(temp).buffered().use { it.writeString(value) }
        SystemFileSystem.atomicMove(temp, file)
    }

    override suspend fun delete(key: String) =
        io {
            SystemFileSystem.delete(fileFor(key), mustExist = false)
        }

    private fun fileFor(key: String): Path {
        requireStorageName(key)
        return Path(directory, "$key.json")
    }

    private suspend fun <T> io(block: () -> T): T = mutex.withLock { withContext(storageIoDispatcher) { block() } }
}
