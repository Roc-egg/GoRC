package com.go.rc

import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.PublicServers
import com.go.rc.data.TrustedHost
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * 用户设置（docs/01-product-design.md §8.5），由 [com.go.rc.data.SettingsRepository] 持久化为带版本号的 JSON。
 *
 * 属性名就是 JSON 字段名：改名或改类型必须提升版本并写迁移；只追加带默认值的新字段不需要。
 */
@Serializable
data class AppSettings(
    val qualityMode: QualityMode = QualityMode.AUTO,
    val maxFps: Int = FrameRateLimit.DEFAULT,
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    /**
     * 自己的信令服务器地址；空串时用打包者内置的 [BuildInfo.DEFAULT_SIGNAL_SERVER]，它也为空就看有没有选公共服务器。
     * 有自己的服务器时不连公共服务器（ADR-040）。
     */
    val signalServer: String = "",
    /** 勾选的公共牵线服务器的 id（[PublicServers]，ADR-040）；默认一个都不选，不选就不连。 */
    val publicMeeting: Set<String> = emptySet(),
    /** 勾选的公共 STUN 服务器的 id。 */
    val publicStun: Set<String> = emptySet(),
    /** 自己的 TURN 中继地址（[parseRelayAddress]）；空串表示使用信令服务器下发的中继。可以只自建中继，牵线用公共服务器。 */
    val relayServer: String = "",
    /** 自建中继的长期凭据（coturn `user=` 配置）。 */
    val relayUsername: String = "",
    /** 中继密码只存平台安全存储（[com.go.rc.core.storage.SecretStore]），不写进设置 JSON。 */
    @Transient
    val relayCredential: String = "",
    val lanOnly: Boolean = false,
    /** 被控端在局域网内发布本机并监听直连（docs/03 §10，ADR-024）；关闭后只能经服务器连接本机。 */
    val lanDirect: Boolean = true,
    val forceRelay: Boolean = false,
    /** 被控时弹出确认窗口；关闭后都直接接受（docs/01 §7.3、docs/03 §8）。用固定密码连接的不看这一项（ADR-046）。 */
    val requireApproval: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** 被控时用图片或文字盖住本机屏幕（docs/01 §8.4、ADR-034）；只有电脑能做到。 */
    val privacyScreen: Boolean = false,
    val privacyBackground: PrivacyBackground = PrivacyBackground.DAWN,
    /** 隐私屏上的文字；null 为没有改过，用默认的那一句，空串为不显示文字。 */
    val privacyText: String? = null,
    /** 被控会话结束后锁定电脑：隐私屏一撤，桌面就露出来了。 */
    val lockAfterControl: Boolean = false,
    /** 自动检查更新（ADR-037）；“仅局域网”打开时不检查。 */
    val autoCheckUpdate: Boolean = true,
    /** 用户选了“跳过这个版本”：自动检查到它时不再弹窗，更新的版本照常提醒。 */
    val skippedUpdate: String = "",
    /** 自启动已经按默认打开过，或用户自己动过开关：不再自动打开（[Autostart]）。 */
    val autostartDecided: Boolean = false,
    /** 关闭窗口后在后台继续运行，照常可以被连接；关掉后关闭窗口就退出（桌面，ADR-038）。 */
    val keepRunning: Boolean = true,
    /** 接着电源时不让电脑自己睡眠（ADR-046），睡着了就连不上。 */
    val keepAwake: Boolean = false,
    /** 控制别的设备时放不放它的声音（ADR-045）：工具栏上的喇叭，选一次以后都照这样。 */
    val soundOn: Boolean = true,
) {
    /** 所有连接都只走中继（docs/02 §5.2）；“仅局域网”不连服务器，也就没有中继。 */
    val relayOnly: Boolean get() = forceRelay && !lanOnly

    /** 用哪些公共服务器；填了自己的信令服务器、或只用局域网时不用。 */
    val usesPublicServers: Boolean
        get() =
            !lanOnly && signalServer.isBlank() && BuildInfo.DEFAULT_SIGNAL_SERVER.isBlank() &&
                PublicServers.meeting(publicMeeting).isNotEmpty()

    /** 选上或取消一个牵线服务器。选第一个时顺带选上推荐的 STUN：没有它查不到公网地址，用户多半想不到要另外选。 */
    fun toggleMeeting(id: String): AppSettings {
        val next = if (id in publicMeeting) publicMeeting - id else publicMeeting + id
        val stun = if (publicMeeting.isEmpty() && publicStun.isEmpty()) PublicServers.suggestedStun else publicStun
        return copy(publicMeeting = next, publicStun = stun)
    }

    fun toggleStun(id: String): AppSettings = copy(publicStun = if (id in publicStun) publicStun - id else publicStun + id)

    /** 在局域网里发布本机、接受直连。强制中继时停用：那等于把本机地址告诉局域网里的每个人。 */
    val acceptsLan: Boolean get() = lanDirect && !relayOnly
}

/** 隐私屏的背景。 */
@Serializable
enum class PrivacyBackground {
    @SerialName("dawn")
    DAWN,

    @SerialName("black")
    BLACK,

    @SerialName("image")
    IMAGE,
}

/** 界面用浅色还是深色（docs/01 §8.5）。 */
@Serializable
enum class ThemeMode {
    @SerialName("system")
    SYSTEM,

    @SerialName("light")
    LIGHT,

    @SerialName("dark")
    DARK,
}

/** 发起连接的目标（docs/01 §7.2、§7.5）。 */
sealed interface ConnectTarget {
    /** 界面上显示的对方：设备码按 3 位分组，局域网设备显示名称与地址。 */
    val label: String

    /** 按设备码连接：经服务器，或该设备就在局域网里时直连。[lanHint] 是粘贴的连接信息里一并给出的局域网地址，先试它。 */
    data class Device(
        val deviceId: DeviceId,
        val lanHint: LanAddress? = null,
    ) : ConnectTarget {
        override val label: String get() = deviceId.formatted()
    }

    /** 按局域网地址直连；从发现列表选中时带着对方的名称与身份指纹（连上后核对，docs/03 §10）。 */
    data class Lan(
        val address: LanAddress,
        val name: String? = null,
        val fingerprint: String? = null,
    ) : ConnectTarget {
        override val label: String get() = name?.takeIf { it.isNotBlank() }?.let { "$it（$address）" } ?: address.toString()
    }

    /** 从“信任的设备”里选的：不用地址和密码，怎么找到对方由连接时决定（docs/01 §7.3）。 */
    data class Trusted(
        val host: TrustedHost,
    ) : ConnectTarget {
        override val label: String get() = host.name
    }
}

/** 连上以后做什么（ADR-042）。 */
enum class ConnectPurpose {
    CONTROL,

    /** 只看画面，不操作。 */
    VIEW,

    /** 只传文件，没有画面。 */
    FILES,
}

/** 发起的一次连接请求；[password] 是粘贴的连接信息里的临时密码，有它时不再询问。 */
data class ConnectRequest(
    val target: ConnectTarget,
    val purpose: ConnectPurpose = ConnectPurpose.CONTROL,
    val password: String? = null,
    /** 已经知道对方是什么平台时；局域网直连会以对方自己报的为准。 */
    val peerPlatform: DevicePlatform? = null,
)

/**
 * 向对方申请哪些权限。用户自己选了“仅查看”就只看画面；对方本来就只能看（iPhone、鸿蒙）时那是唯一的连法，不是用户的选择，
 * 文件照样要能传（ADR-041）。
 */
internal fun requestedPermissions(
    purpose: ConnectPurpose,
    peerPlatform: DevicePlatform?,
): Set<SessionPermission> =
    when {
        purpose == ConnectPurpose.FILES -> SessionPermission.FILES_ONLY
        purpose == ConnectPurpose.CONTROL -> SessionPermission.ATTENDED_DEFAULT
        peerPlatform?.capabilities?.canAcceptInput == false -> setOf(SessionPermission.VIEW_SCREEN, SessionPermission.FILE_TRANSFER)
        else -> setOf(SessionPermission.VIEW_SCREEN)
    }
