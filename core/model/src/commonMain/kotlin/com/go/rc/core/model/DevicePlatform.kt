package com.go.rc.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 客户端运行的平台。 */
@Serializable
enum class DevicePlatform {
    @SerialName("android")
    ANDROID,

    @SerialName("ios")
    IOS,

    @SerialName("harmonyos")
    HARMONY_OS,

    @SerialName("windows")
    WINDOWS,

    @SerialName("macos")
    MACOS,

    @SerialName("web")
    WEB,

    /** 桌面 Linux（ADR-036）。旧版本不认识它，会丢弃带有它的消息：信令服务端要先更新。 */
    @SerialName("linux")
    LINUX,
}

/**
 * 某个平台作为主控端或被控端的能力上限，对应 docs/01-product-design.md §4 的平台能力矩阵。
 *
 * 这里描述的是产品目标能力；运行时还要叠加系统版本、权限授予和硬件编解码检测结果。
 */
data class PlatformCapabilities(
    /** 能否作为主控端发起连接、观看并操作其他设备。 */
    val canControlOthers: Boolean,
    /** 能否作为被控端共享屏幕画面。 */
    val canShareScreen: Boolean,
    /** 作为被控端时能否接受远程键鼠或触控输入。 */
    val canAcceptInput: Boolean,
    /** 作为被控端时系统让不让应用采集正在播放的声音（ADR-045）；还要看系统版本。 */
    val canShareAudio: Boolean,
    /** 能否设固定密码、登录后不用人点就能被控（ADR-046）；锁屏与登录界面另说。 */
    val canRunUnattended: Boolean,
    /** 能否通过 mDNS 发现和被发现局域网设备。 */
    val supportsLanDiscovery: Boolean,
)

/** 平台能力矩阵；修改时同步更新 docs/01-product-design.md §4。 */
val DevicePlatform.capabilities: PlatformCapabilities
    get() =
        when (this) {
            // 操控依赖无障碍服务注入手势；Android 14 起每次屏幕采集都要用户确认，无法无人值守。
            DevicePlatform.ANDROID -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = true,
                    canAcceptInput = true,
                    canShareAudio = true,
                    canRunUnattended = false,
                    supportsLanDiscovery = true,
                )
            }

            // 系统不向第三方开放输入注入，只能经 ReplayKit 广播扩展共享画面。
            DevicePlatform.IOS -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = true,
                    canAcceptInput = false,
                    canShareAudio = false,
                    canRunUnattended = false,
                    supportsLanDiscovery = true,
                )
            }

            // 被控时只共享画面（AVScreenCapture，ADR-031）。注入输入要受限权限与上架审核（ADR-013、ADR-021），落实后再把
            // canAcceptInput 改为 true，并同步 docs/01 §4。
            DevicePlatform.HARMONY_OS -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = true,
                    canAcceptInput = false,
                    canShareAudio = false,
                    canRunUnattended = false,
                    supportsLanDiscovery = true,
                )
            }

            DevicePlatform.WINDOWS, DevicePlatform.MACOS -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = true,
                    canAcceptInput = true,
                    canShareAudio = true,
                    canRunUnattended = true,
                    supportsLanDiscovery = true,
                )
            }

            // 登录界面与锁屏界面操作不了（ADR-036），登录之后可以无人值守。
            DevicePlatform.LINUX -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = true,
                    canAcceptInput = true,
                    canShareAudio = true,
                    canRunUnattended = true,
                    supportsLanDiscovery = true,
                )
            }

            // 浏览器只做主控端：没有输入注入能力，也无法收发 mDNS。
            DevicePlatform.WEB -> {
                PlatformCapabilities(
                    canControlOthers = true,
                    canShareScreen = false,
                    canAcceptInput = false,
                    canShareAudio = false,
                    canRunUnattended = false,
                    supportsLanDiscovery = false,
                )
            }
        }
