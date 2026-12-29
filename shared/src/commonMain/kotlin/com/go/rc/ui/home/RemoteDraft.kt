package com.go.rc.ui.home

import com.go.rc.AppSettings
import com.go.rc.BuildInfo
import com.go.rc.ConnectTarget
import com.go.rc.core.model.DeviceId
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.PublicServers
import com.go.rc.data.ConnectionShareText
import com.go.rc.data.TrustedHost
import com.go.rc.ui.devices.DeviceEntry

/**
 * 粘贴的连接信息写明了对方用哪些公共服务器，而本机碰不上它们时的说明（ADR-040）；碰得上、没有写明或只用局域网时为 null。
 * 有一个相同就够了，所以只建议加上其中第一个。
 */
internal fun publicMismatch(
    draft: RemoteDraft,
    settings: AppSettings,
    onUse: (String) -> Unit,
): PublicMismatch? {
    val theirs = PublicServers.meeting(draft.publicServers)
    if (theirs.isEmpty() || settings.lanOnly) return null
    if (settings.signalServer.isNotBlank() ||
        BuildInfo.DEFAULT_SIGNAL_SERVER.isNotBlank()
    ) {
        return PublicMismatch(theirs.first().name, onUse = null)
    }
    if (theirs.any { it.id in settings.publicMeeting }) return null
    return PublicMismatch(theirs.first().name) { onUse(theirs.first().id) }
}

/**
 * 首页“对方”输入框的内容（由 App 持有，在设备列表里选一台设备时也会填进来）。
 * [trusted]、[lanDevice]、[lanHint]、[password] 只在输入框文字没被改动时有效：用户一改就清掉，免得把密码用在别的设备上。
 */
internal data class RemoteDraft(
    val text: String = "",
    /** 从列表里选的、信任了本机的设备：不用密码，怎么找到它由连接时决定（docs/01 §7.3）。 */
    val trusted: TrustedHost? = null,
    /** 从发现列表选中的设备（输入框里是它的地址）。 */
    val lanDevice: LanDevice? = null,
    /** 粘贴的连接信息里同时有设备码与局域网地址时的地址：先试局域网，连不上再经服务器。 */
    val lanHint: LanAddress? = null,
    /** 粘贴的临时密码；有它时连接不再询问密码。 */
    val password: String? = null,
    /** 粘贴的连接信息里写明的、对方在用的公共服务器。 */
    val publicServers: Set<String> = emptySet(),
) {
    /** 输入框内容对应的连接目标；既不是有效设备码也不是局域网地址时为 null。 */
    fun target(): ConnectTarget? {
        trusted?.let { return ConnectTarget.Trusted(it) }
        lanDevice?.let { return ConnectTarget.Lan(it.address, it.name, it.fingerprint) }
        if (text.all { it.isDigit() || it == ' ' }) {
            return DeviceId.parse(text.filter { it.isDigit() })?.let { ConnectTarget.Device(it, lanHint) }
        }
        return LanAddress.parse(text)?.let { ConnectTarget.Lan(it) }
    }

    /** 认得出是哪台设备时的名称：从列表里选的，或输入的设备码、地址与列表里的一致。 */
    fun peerName(devices: List<DeviceEntry>): String? {
        trusted?.let { return it.name }
        lanDevice?.let { device -> return device.name.ifBlank { null } }
        if (text.isBlank() || target() == null) return null
        return devices.firstOrNull { it.address == text || it.lan?.address?.toString() == text }?.name
    }

    companion object {
        /** 在设备列表里选中一台设备：信任本机的免密连接，局域网里的按地址直连，其余按设备码。 */
        fun forDevice(entry: DeviceEntry): RemoteDraft =
            when {
                entry.trusted != null -> RemoteDraft(text = entry.address ?: entry.name, trusted = entry.trusted)
                entry.lan != null -> RemoteDraft(text = entry.lan.address.toString(), lanDevice = entry.lan)
                else -> RemoteDraft(text = entry.address.orEmpty())
            }

        /** 从一段文字（粘贴的连接信息，或只是设备码、地址）得到输入框内容；什么都认不出时返回 null。 */
        fun fromText(text: String): RemoteDraft? {
            ConnectionShareText.parse(text)?.let { share ->
                val deviceId = share.deviceId
                return if (deviceId != null) {
                    RemoteDraft(
                        text = deviceId.formatted(),
                        lanHint = share.lanAddress,
                        password = share.password,
                        publicServers = share.publicServers,
                    )
                } else {
                    RemoteDraft(text = share.lanAddress.toString(), password = share.password)
                }
            }
            val trimmed = text.trim()
            if (trimmed.all { it.isDigit() || it == ' ' }) {
                DeviceId
                    .parse(
                        trimmed.filter { it.isDigit() },
                    )?.let { return RemoteDraft(it.formatted()) }
            }
            return LanAddress.parse(trimmed)?.let { RemoteDraft(it.toString()) }
        }
    }
}
