package com.go.rc

import com.go.rc.core.signal.LocalLinkKeys
import com.go.rc.core.storage.AppDirectories
import com.go.rc.core.storage.IosKeychain
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SharedDocumentStore
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.AssignedDeviceIdRepository
import com.go.rc.data.SettingsRepository
import com.go.rc.data.TrustedDevicesRepository
import kotlinx.serialization.json.Json
import platform.Foundation.NSBundle

/** 两个进程的版本总是一致（同一个安装包），仍忽略不认识的字段，免得以后只改一边时直接失败。 */
internal val SharingJson = Json { ignoreUnknownKeys = true }

/**
 * 主应用与广播扩展共用的数据（ADR-031）：设备身份、设置、信任的设备、设备码放在共享钥匙串里，扩展才能以本机的身份被连接。
 * 最近连接只有主应用用，留在原处。
 */
internal class IosSharedData private constructor(
    val documents: SharedDocumentStore,
    private val secrets: SecretStore,
) {
    /** 扩展开始监听后写下怎么连它，结束时删掉。 */
    suspend fun publishLink(keys: LocalLinkKeys?) {
        if (keys == null) {
            secrets.delete(LINK_SECRET)
        } else {
            secrets.put(LINK_SECRET, SharingJson.encodeToString(LocalLinkKeys.serializer(), keys).encodeToByteArray())
        }
    }

    /** 扩展留下的连接方法；没有在共享时为 null（扩展被系统直接结束时可能是过期的，连不上而已）。 */
    suspend fun link(): LocalLinkKeys? =
        secrets.get(LINK_SECRET)?.decodeToString()?.let {
            runCatching { SharingJson.decodeFromString(LocalLinkKeys.serializer(), it) }.getOrNull()
        }

    companion object {
        /**
         * [own] 为主应用自己的目录，扩展传 null。这次签名没有带上共享钥匙串时返回 null：主应用照旧用自己的目录，
         * 不提供共享屏幕；其余功能不受影响。
         */
        suspend fun open(own: AppDirectories?): IosSharedData? {
            val suffix = NSBundle.mainBundle.objectForInfoDictionaryKey("GorcKeychainGroup") as? String ?: return null
            val group = IosKeychain.findGroup(suffix) ?: return null
            IosKeychain.accessGroup = group
            val secrets = platformSecretStore(own)
            val names = setOf(SettingsRepository.SETTINGS_KEY, TrustedDevicesRepository.KEY, AssignedDeviceIdRepository.KEY)
            val documents = SharedDocumentStore(own?.let(::platformDocumentStore), secrets, names)
            documents.adopt()
            return IosSharedData(documents, secrets)
        }

        private const val LINK_SECRET = "sharing-link"
    }
}
