package com.go.rc.ui.devices

import com.go.rc.ConnectPurpose
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.capabilities
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.RecentConnection
import com.go.rc.data.TrustedHost

/**
 * 设备列表里的一台设备（docs/01 §8.3）：连上过的设备（[trusted]，不一定免密）、局域网里发现的设备、最近连接三个来源合成一条，
 * 同一台设备不会出现几次。三个来源至少有一个不为 null。
 */
internal data class DeviceEntry(
    val trusted: TrustedHost? = null,
    val lan: LanDevice? = null,
    val recent: RecentConnection? = null,
) {
    /** 对方可能没有报名称，这时显示设备码或地址。 */
    val name: String
        get() =
            listOf(trusted?.name, recent?.name, lan?.name).firstOrNull { !it.isNullOrBlank() }
                ?: address.orEmpty()

    val platform: DevicePlatform? get() = trusted?.platform ?: recent?.platform ?: lan?.platform

    val nearby: Boolean get() = lan != null

    /** 对方现在没有监听（没有在共享屏幕的 iPhone），连不上，只在列表里显示它在（ADR-030）。 */
    val controllable: Boolean get() = lan?.controllable != false

    /** 对方只共享画面、不接受操作（iOS、鸿蒙，ADR-031）：不提供“远程控制”，直接以仅查看连接。 */
    val viewOnly: Boolean get() = lan?.acceptsInput == false || platform?.capabilities?.canAcceptInput == false

    /** 对方只能看时，“远程控制”就是看画面。 */
    fun supported(purpose: ConnectPurpose): ConnectPurpose =
        if (viewOnly && purpose == ConnectPurpose.CONTROL) ConnectPurpose.VIEW else purpose

    /** 对方信任本机，点一下就能连。 */
    val passwordless: Boolean get() = trusted?.confirmed == true

    /** 设备码；没有时是局域网地址。 */
    val address: String?
        get() =
            (trusted?.deviceId ?: recent?.deviceId ?: lan?.deviceId)?.formatted()
                ?: lan?.address?.toString()
                ?: trusted?.lanAddress

    val lastConnectedAtMillis: Long?
        get() = listOfNotNull(trusted?.lastConnectedAtMillis, recent?.lastConnectedAtMillis).maxOrNull()

    /** 现在在局域网里就是直连；否则是上次连接用的链路，没有记录过时为 null。 */
    val path: ConnectionPath?
        get() =
            when {
                !controllable -> null
                nearby -> ConnectionPath.LAN_DIRECT
                else -> recent?.lastPath
            }

    /** 列表的稳定键，也决定图标用哪一段颜色；同一台设备进出局域网时不变。 */
    val key: String
        get() = trusted?.publicKey ?: recent?.deviceId?.toString() ?: lan?.fingerprint.orEmpty()

    fun matches(query: String): Boolean {
        val text = query.trim()
        if (text.isEmpty() || name.contains(text, ignoreCase = true)) return true
        // 设备码按 3 位分组显示，用户可能连着输入。
        val compact = text.filterNot { it == ' ' }
        return listOfNotNull(address, lan?.address?.toString()).any { it.filterNot { c -> c == ' ' }.contains(compact, ignoreCase = true) }
    }
}

/** 设备页的筛选。 */
internal enum class DeviceFilter {
    ALL,
    NEARBY,

    /** 信任了本机、可以免密连接的。 */
    PASSWORDLESS,
    ;

    fun accepts(entry: DeviceEntry): Boolean =
        when (this) {
            ALL -> true
            NEARBY -> entry.nearby
            PASSWORDLESS -> entry.passwordless
        }
}

/**
 * 合并三个来源：局域网里的先列，其余按最近连接时间从新到旧，再按名称；不能被控的排在最后，不占首页的位置。
 *
 * 信任的设备只按身份指纹认局域网里的它，不按设备码：局域网设备的设备码是对方自报、未经认证的（docs/03 §10），
 * 按它合并的话，冒用设备码的机器会顶着用户信任的名字出现，并带上“免密”标记。最近连接只是记录，按设备码合并。
 */
internal fun mergeDevices(
    trustedHosts: List<TrustedHost>,
    lanDevices: List<LanDevice>,
    recentConnections: List<RecentConnection>,
): List<DeviceEntry> {
    val lanLeft = lanDevices.toMutableList()
    val recentLeft = recentConnections.toMutableList()

    fun <T> MutableList<T>.pull(predicate: (T) -> Boolean): T? = firstOrNull(predicate)?.also { remove(it) }
    val trusted =
        trustedHosts.map { host ->
            DeviceEntry(
                trusted = host,
                lan = lanLeft.pull { it.fingerprint == host.fingerprint },
                recent = host.deviceId?.let { id -> recentLeft.pull { it.deviceId == id } },
            )
        }
    // 设备码已经属于某台信任的设备、指纹却对不上的，单独列出来，不与任何记录合并。
    val lan =
        lanLeft.map { device ->
            DeviceEntry(lan = device, recent = device.deviceId?.let { id -> recentLeft.pull { it.deviceId == id } })
        }
    val recent = recentLeft.map { DeviceEntry(recent = it) }
    return (trusted + lan + recent).sortedWith(
        compareByDescending<DeviceEntry> { it.controllable }
            .thenByDescending { it.nearby }
            .thenByDescending { it.lastConnectedAtMillis ?: 0L }
            .thenBy { it.name },
    )
}
