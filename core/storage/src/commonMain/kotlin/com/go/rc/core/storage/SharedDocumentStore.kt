package com.go.rc.core.storage

/**
 * 把 [names] 里的文档放进两个进程都能读写的 [shared]，其余留在 [own]（iOS 的主应用与广播扩展，ADR-031）。
 *
 * 用钥匙串而不是 App Group 目录：App Group 要在开发者账号里登记，免费账号用命令行登记不上，用户重签安装（ADR-022）时也常常丢掉；
 * 钥匙串访问组不用登记。这些文档都只有几 KB。
 */
class SharedDocumentStore(
    private val own: DocumentStore?,
    private val shared: SecretStore,
    private val names: Set<String>,
) : DocumentStore {
    override suspend fun read(key: String): String? = if (key in names) shared.get(entry(key))?.decodeToString() else own?.read(key)

    override suspend fun write(
        key: String,
        value: String,
    ) {
        if (key in names) shared.put(entry(key), value.encodeToByteArray()) else own?.write(key, value)
    }

    override suspend fun delete(key: String) {
        if (key in names) shared.delete(entry(key)) else own?.delete(key)
    }

    /**
     * 主应用启动时调用：第一次把原来的文档复制过去，原文档不动。钥匙串在卸载后仍保留，所以重新安装后（[own] 里没有标记）也走一遍，
     * 清掉上次留下的内容，与其他平台卸载即清空一致。
     */
    suspend fun adopt() {
        val files = own ?: return
        if (files.read(MARKER) != null) return
        for (name in names) {
            val existing = files.read(name)
            if (existing != null) write(name, existing) else delete(name)
        }
        files.write(MARKER, "{}")
    }

    private fun entry(key: String) = "document.$key"

    private companion object {
        const val MARKER = "shared-documents"
    }
}
