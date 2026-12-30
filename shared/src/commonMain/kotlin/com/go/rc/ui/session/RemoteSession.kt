package com.go.rc.ui.session

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.go.rc.ConnectRequest
import com.go.rc.ConnectTarget
import com.go.rc.FilesHost
import com.go.rc.core.model.DeviceId
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.TrustedHost
import com.go.rc.encodePublicKey
import com.go.rc.trustedHostFor
import com.go.rc.ui.devices.DeviceEntry
import com.go.rc.ui.files.FilesState
import com.go.rc.ui.files.current
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 主控端已建立的加密会话与其上的媒体连接（本机没有传输实现时 [link] 为 null）。
 *
 * 切到别的标签时会话页会收走，所以文件传到哪里、统计开没开都记在这里，不记在页面里。
 */
@Stable
internal class RemoteSession(
    val request: ConnectRequest,
    val secure: SecureSession,
    val link: PeerLink?,
    filesHost: FilesHost?,
    private val parent: CoroutineScope,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    /** 对方授予了文件权限、两边都支持时才有（ADR-041）。 */
    val files: FilesState? = link?.files?.let { transfers -> filesHost?.let { FilesState(transfers, it, scope) } }

    /** 文件窗口（手机上是整页）开着；[fileRequests] 每次变化都把它叫到前面。 */
    var showFiles by mutableStateOf(false)
        private set
    var fileRequests by mutableIntStateOf(0)
        private set
    var showStats by mutableStateOf(false)

    /** 要断开、而文件还在传：正在问用户，点了“关闭”就执行它。 */
    var pendingLeave by mutableStateOf<(() -> Unit)?>(null)

    /** 不是本机主动结束的：标签留着，说明原因。 */
    var ended by mutableStateOf<CloseReason?>(null)
        private set

    /** 媒体连接建成过：之后再断是网络中断，从没建成过才可能是两边的网络打不通。 */
    var everConnected = false
        private set

    val name: String get() = secure.peer.name.ifBlank { request.target.label }

    init {
        link?.let { scope.launch { it.state.first { state -> state is LinkState.Connected }.also { everConnected = true } } }
        scope.launch {
            val reason = secure.ended.first { it != null }
            if (reason != CloseReason.LOCAL_HANGUP) ended = reason
        }
    }

    fun openFiles() {
        showFiles = true
        fileRequests += 1
    }

    /** 关闭只传文件的窗口就是断开（ADR-042）：还在传时把窗口叫到前面、先问一句，否则直接 [leave]。 */
    fun requestLeave(leave: () -> Unit) {
        val transferring =
            files
                ?.transfers
                ?.transfers
                ?.value
                ?.current() != null
        if (transferring && ended == null) {
            pendingLeave = leave
            openFiles()
        } else {
            leave()
        }
    }

    fun closeFiles() {
        showFiles = false
    }

    fun close() {
        parent.launch {
            secure.close()
            scope.cancel()
        }
    }

    /**
     * 对方的设备码：服务器认证过的、用户自己输入的，或信任记录里的。局域网设备自报的设备码未经认证（docs/03 §10），
     * 记下来以后可能连到别的机器，所以不用。
     */
    fun knownDeviceId(): DeviceId? =
        secure.peer.deviceId ?: when (val target = request.target) {
            is ConnectTarget.Device -> target.deviceId
            is ConnectTarget.Trusted -> target.host.deviceId
            is ConnectTarget.Lan -> null
        }
}

/** 这个会话连的就是 [target]：连过的设备都记着公钥，先按它认；认不出时按设备码与地址。 */
internal fun RemoteSession.isPeerOf(
    target: ConnectTarget,
    hosts: List<TrustedHost>,
    lanDevices: List<LanDevice>,
): Boolean {
    trustedHostFor(target, hosts, lanDevices)?.let { return it.publicKey == encodePublicKey(secure.peer.publicKey) }
    return when (target) {
        is ConnectTarget.Trusted -> false
        is ConnectTarget.Device -> knownDeviceId() == target.deviceId
        is ConnectTarget.Lan -> (secure.peer.address as? PeerAddress.Lan)?.host == target.address.host
    }
}

internal fun RemoteSession.isPeerOf(entry: DeviceEntry): Boolean =
    entry.trusted?.let { it.publicKey == encodePublicKey(secure.peer.publicKey) }
        ?: ((secure.peer.address as? PeerAddress.Lan)?.host?.let { it == entry.lan?.address?.host } == true)
