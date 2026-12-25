package com.go.rc.update

/** 语义化版本的三段数字；带后缀的预发布版不参与自动更新，不解析。 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int = compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val Pattern = Regex("""(\d{1,4})\.(\d{1,4})\.(\d{1,4})""")

        fun parse(text: String): AppVersion? =
            Pattern.matchEntire(text.trim())?.destructured?.let { (major, minor, patch) ->
                AppVersion(major.toInt(), minor.toInt(), patch.toInt())
            }
    }
}

/** 一个已发布的版本：[checksums] 为安装包文件名 → SHA-256（小写十六进制）。 */
data class Release(
    val version: AppVersion,
    val checksums: Map<String, String> = emptyMap(),
    /** 更新说明的纯文字；取不到时为 null，不影响更新。 */
    val notes: String? = null,
)

/**
 * 解析发布附带的 `SHA256SUMS`（docs/05 §9）。版本号从文件名 `GoRC-<版本>-…` 里取，所以不必请求有次数限制的 GitHub 接口。
 * 文件名之后要拼进下载地址与本地路径，只接受我们自己的命名格式；版本不一致说明文件被改过或传错了，整份不用。
 */
internal fun parseChecksums(text: String): Release? {
    val checksums =
        text
            .lineSequence()
            .mapNotNull { ChecksumLine.matchEntire(it.trim())?.destructured }
            .associate { (hash, name) -> name to hash.lowercase() }
    val versions = checksums.keys.mapNotNull { PackageName.matchEntire(it)?.groupValues?.get(1) }.distinct()
    val version = versions.singleOrNull()?.let(AppVersion::parse) ?: return null
    return Release(version, checksums.filterKeys(PackageName::matches))
}

private val ChecksumLine = Regex("""([0-9a-fA-F]{64})\s+\*?(\S+)""")
private val PackageName = Regex("""GoRC-(\d{1,4}\.\d{1,4}\.\d{1,4})-[a-z0-9.-]{1,40}""")

/**
 * 发布说明（Markdown）→ 弹窗里的纯文字：去掉标记、表格与引用，“下载”一节起与应用内更新无关，截掉。
 */
internal fun plainNotes(markdown: String): String {
    val lines =
        markdown
            .lineSequence()
            .map { it.trim() }
            .takeWhile { !DownloadHeading.matches(it) }
            .filterNot { it.startsWith("|") || it.startsWith(">") || it.startsWith("```") }
            .map { line ->
                line
                    .replace(LinkMark, "$1")
                    .replace("**", "")
                    .replace("`", "")
                    .replace(Regex("^#{1,6}\\s*"), "")
                    .replace(Regex("^[-*]\\s+"), "• ")
            }
    return lines
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
        .take(MAX_NOTES)
}

private val DownloadHeading = Regex("^#{1,3}\\s*(下载|安装|Download).*")
private val LinkMark = Regex("""\[([^\]]*)]\([^)]*\)""")
private const val MAX_NOTES = 4_000
