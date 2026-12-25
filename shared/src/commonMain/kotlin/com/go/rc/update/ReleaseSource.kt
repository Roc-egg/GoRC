package com.go.rc.update

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 最新版本从哪里来。 */
interface ReleaseSource {
    /** 最新的正式版本；格式不认识时返回 null，网络错误抛异常。 */
    suspend fun latest(): Release?

    /** 给用户看的下载页。 */
    fun pageUrl(version: AppVersion): String

    /** 安装包的下载地址。 */
    fun downloadUrl(
        version: AppVersion,
        fileName: String,
    ): String
}

/**
 * GitHub Releases（ADR-037）。[baseUrl] 为 `https://github.com/<所有者>/<仓库>/releases`；`latest` 不包含预发布。
 *
 * 版本与校验值取自 `SHA256SUMS`，更新说明另外从 GitHub 接口取：接口按 IP 限次数、有的网络打不开，取不到就不显示说明。
 */
internal class GitHubReleases(
    private val http: HttpClient,
    private val baseUrl: String,
) : ReleaseSource {
    override suspend fun latest(): Release? {
        val response = http.get("$baseUrl/latest/download/SHA256SUMS")
        check(response.status.isSuccess()) { "HTTP ${response.status.value}" }
        val release = parseChecksums(response.bodyAsText()) ?: return null
        return release.copy(notes = notes(release.version))
    }

    override fun pageUrl(version: AppVersion): String = "$baseUrl/tag/v$version"

    override fun downloadUrl(
        version: AppVersion,
        fileName: String,
    ): String = "$baseUrl/download/v$version/$fileName"

    private suspend fun notes(version: AppVersion): String? {
        val repository = baseUrl.removePrefix(GITHUB).takeIf { it != baseUrl }?.removeSuffix("/releases") ?: return null
        return try {
            val response =
                http.get("https://api.github.com/repos/$repository/releases/tags/v$version") {
                    header(HttpHeaders.Accept, "application/vnd.github+json")
                }
            if (!response.status.isSuccess()) return null
            val body = (Json.parseToJsonElement(response.bodyAsText()) as? JsonObject)?.get("body")?.jsonPrimitive?.contentOrNull
            body?.let(::plainNotes)?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val GITHUB = "https://github.com/"
    }
}

/** 网页版的更新方式，由 Web 宿主提供。 */
class WebUpdate(
    /** 网站上 `version.json` 的内容。 */
    val deployedVersion: suspend () -> String,
    val reload: () -> Unit,
)

/** 网页版：看网站上部署的是不是更新的版本（构建时生成的 `version.json`），刷新就能用上，不必去 GitHub。 */
internal class DeployedVersion(
    private val fetch: suspend () -> String,
) : ReleaseSource {
    override suspend fun latest(): Release? =
        try {
            val version =
                Json
                    .parseToJsonElement(fetch())
                    .jsonObject["version"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            version?.let(AppVersion::parse)?.let(::Release)
        } catch (_: IllegalArgumentException) {
            null // 旧的部署没有这个文件，服务器可能返回首页的 HTML
        }

    override fun pageUrl(version: AppVersion): String = ""

    override fun downloadUrl(
        version: AppVersion,
        fileName: String,
    ): String = ""
}
