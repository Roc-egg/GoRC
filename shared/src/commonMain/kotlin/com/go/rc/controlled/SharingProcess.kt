package com.go.rc.controlled

import com.go.rc.LocalDeviceStatus
import com.go.rc.PendingApproval
import com.go.rc.ServerConnection
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.handshake.ApprovalRequest
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.signal.LanAddress
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 被控会话由本应用的另一个进程接手（iOS 27 以下，ADR-032）：主应用退到后台就会被系统挂起，会话只能放在广播扩展里。
 * 主应用照常监听与确认，用户接受后经它弹出系统的广播窗口，再把会话交过去；扩展运行期间显示它的状态、替它弹确认窗口。
 */
interface SharingProcess {
    /** 扩展报告的状态；没有在共享时为 null。 */
    val status: StateFlow<SharingStatus?>

    /** 用户接受连接后是否由扩展接手；iOS 27 起会话留在主应用里，为 false。 */
    val handsOver: Boolean

    /** 正在交接：主应用还要用现有的连接告诉对方换到哪里，这期间不能让开。 */
    val handingOver: StateFlow<Boolean>

    /**
     * 弹出系统的广播窗口，等扩展启动并认下身份公钥为 [publicKey] 的主控端。返回对方应当重连的端口，[relayed] 时为 0；
     * 用户没有开始共享时返回 null。
     */
    suspend fun handOver(
        publicKey: String,
        permissions: Set<SessionPermission>,
        relayed: Boolean,
    ): Int?

    /** 让扩展做一件事；没有在共享时什么也不做。 */
    fun send(command: SharingCommand)
}

/** 扩展报告的状态，只经两个进程之间的本机连接传送，不落盘（其中有临时密码）。 */
@Serializable
data class SharingStatus(
    val password: String? = null,
    val deviceId: String? = null,
    val lanAddress: String? = null,
    val connection: String = ServerConnection.OFFLINE.name,
    /** 正在看本机画面的对方。 */
    val peerName: String? = null,
    val approval: SharingApproval? = null,
    /** 扩展已经认下、等着重连过来的主控端的身份公钥。 */
    val expecting: String? = null,
    val publicServers: Set<String> = emptySet(),
) {
    internal fun toLocalStatus(): LocalDeviceStatus =
        LocalDeviceStatus(
            deviceId = deviceId?.let(DeviceId::parse),
            connection = ServerConnection.entries.firstOrNull { it.name == connection } ?: ServerConnection.OFFLINE,
            lanAddress = lanAddress?.let(LanAddress::parse),
            publicServers = publicServers,
        )
}

/** 扩展里等待用户确认的一次连接。 */
@Serializable
data class SharingApproval(
    val sessionId: String,
    val peerName: String,
    val peerPlatform: DevicePlatform,
    /** 经服务器时是对方的设备码，局域网直连时为 null、[lanHost] 是对方的 IP。 */
    val deviceId: String? = null,
    val lanHost: String? = null,
    val safetyNumber: String,
    val requested: Set<SessionPermission>,
    val canTrust: Boolean,
) {
    internal fun toRequest(): ApprovalRequest =
        ApprovalRequest(
            sessionId = sessionId,
            peerName = peerName,
            peerPlatform = peerPlatform,
            peer = deviceId?.let(DeviceId::parse)?.let(PeerAddress::Relay) ?: PeerAddress.Lan(lanHost.orEmpty(), 0, 0),
            safetyNumber = safetyNumber,
            requested = requested,
            canTrust = canTrust,
        )

    internal companion object {
        fun of(pending: PendingApproval): SharingApproval {
            val request = pending.request
            return SharingApproval(
                sessionId = request.sessionId,
                peerName = request.peerName,
                peerPlatform = request.peerPlatform,
                deviceId = (request.peer as? PeerAddress.Relay)?.deviceId?.toString(),
                lanHost = (request.peer as? PeerAddress.Lan)?.host,
                safetyNumber = request.safetyNumber,
                requested = request.requested,
                canTrust = request.canTrust,
            )
        }
    }
}

/** 主应用让扩展做的事。 */
@Serializable
sealed interface SharingCommand {
    @Serializable
    @SerialName("refresh-password")
    data object RefreshPassword : SharingCommand

    /** 断开正在看画面的对方，共享继续，别人还能再连。 */
    @Serializable
    @SerialName("disconnect")
    data object Disconnect : SharingCommand

    /** 结束共享。 */
    @Serializable
    @SerialName("stop")
    data object Stop : SharingCommand

    /** 设置或信任的设备改了，重新读取。 */
    @Serializable
    @SerialName("reload")
    data object Reload : SharingCommand

    /** 用户已经在主应用里接受了身份公钥为 [publicKey] 的主控端，它会重连到扩展。 */
    @Serializable
    @SerialName("expect")
    data class Expect(
        val publicKey: String,
        val permissions: Set<SessionPermission>,
    ) : SharingCommand

    /** 用户对 [sessionId] 的答复；[permissions] 为 null 表示拒绝。 */
    @Serializable
    @SerialName("answer")
    data class Answer(
        val sessionId: String,
        val permissions: Set<SessionPermission>? = null,
        val trustDevice: Boolean = false,
    ) : SharingCommand {
        internal companion object {
            fun of(
                sessionId: String,
                approval: Approval?,
            ): Answer = Answer(sessionId, approval?.permissions, approval?.trustDevice == true)
        }
    }
}
