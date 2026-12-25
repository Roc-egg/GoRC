package com.go.rc.core.signal

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 可用于局域网发现的 IPv4 地址：开启、支持组播、不是回环与点对点隧道（VPN、代理软件的 TUN 网卡），
 * 也不是常见的虚拟机、容器网卡与手机的蜂窝网卡（运营商也用 10/8）；地址在私有网段（10/8、172.16/12、192.168/16）。
 */
internal fun lanInterfaceAddresses(): List<Inet4Address> =
    try {
        NetworkInterface
            .getNetworkInterfaces()
            .toList()
            .filter { networkInterface ->
                runCatching {
                    networkInterface.isUp &&
                        !networkInterface.isLoopback &&
                        !networkInterface.isPointToPoint &&
                        !networkInterface.isVirtual &&
                        networkInterface.supportsMulticast() &&
                        !networkInterface.looksVirtual()
                }.getOrDefault(false)
            }.flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
    } catch (_: Exception) {
        emptyList()
    }

private val VIRTUAL_NAME_PREFIXES =
    listOf("docker", "veth", "vmnet", "vboxnet", "utun", "awdl", "llw", "bridge", "tun", "tap", "zt", "rmnet", "ccmni", "pdp")
private val VIRTUAL_DISPLAY_NAMES =
    listOf("virtualbox", "vmware", "hyper-v", "vethernet", "wsl", "tap-windows", "zerotier", "tailscale", "wireguard", "loopback")

private fun NetworkInterface.looksVirtual(): Boolean {
    val lowerName = name.lowercase()
    val lowerDisplay = displayName.orEmpty().lowercase()
    return VIRTUAL_NAME_PREFIXES.any { lowerName.startsWith(it) } || VIRTUAL_DISPLAY_NAMES.any { it in lowerDisplay }
}
