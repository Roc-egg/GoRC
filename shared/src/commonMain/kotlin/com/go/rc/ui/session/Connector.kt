package com.go.rc.ui.session

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.go.rc.AppServices
import com.go.rc.AppSettings
import com.go.rc.ConnectPurpose
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.ConnectTarget
import com.go.rc.Credential
import com.go.rc.FilesHost
import com.go.rc.LanConnectResult
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.LookupResult
import com.go.rc.data.TrustedHost
import com.go.rc.lanAddresses
import com.go.rc.relayTarget
import com.go.rc.trustedHostFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 发起连接要用到的东西；设置与设备列表在连接过程中会变，每次都取最新的。 */
internal class ConnectContext(
    val scope: CoroutineScope,
    services: () -> AppServices,
    val filesHost: FilesHost?,
    /** 网页不在安全上下文里时不能发起连接。 */
    val secureContext: Boolean,
    val settings: () -> AppSettings,
    val lanDevices: () -> List<LanDevice>,
    val trustedHosts: () -> List<TrustedHost>,
    val localStatus: () -> LocalDeviceStatus,
) {
    val services: AppServices by lazy(services)
}

/** 连接路线：经服务器（[Relay.publicKey] 为服务器登记的对方身份公钥，base64url），或局域网直连。 */
internal sealed interface Route {
    class Relay(
        val deviceId: DeviceId,
        val publicKey: String,
    ) : Route

    /** [fingerprint] 来自发现列表，连上后核对；[fallback] 为局域网连不上时改经服务器连接的设备码。 */
    class Lan(
        val address: LanAddress,
        val fingerprint: String?,
        val fallback: DeviceId?,
    ) : Route
}

/** 等待输入密码的连接；[trustRefused] 为 true 表示先试过免密连接，对方没有信任本机（或已取消）。 */
internal class PasswordPrompt(
    val request: ConnectRequest,
    val route: Route,
    val trustRefused: Boolean = false,
)

/**
 * 发起一次连接（docs/01 §7.2、§7.3、§7.5）：查找对方、问密码、握手、等对方接受、等媒体连接建好，然后交给 [onEstablished]。
 * 首页有一个，控制窗口里的每个标签也各有一个，互不影响。状态只在界面线程上读写。
 */
@Stable
internal class Connector(
    private val context: ConnectContext,
    private val onEstablished: (RemoteSession) -> Unit,
) {
    private val services get() = context.services

    /** 没有连接时的状态：不能发起连接的网页一直显示原因，改动输入框也不清掉。 */
    private val idle = if (context.secureContext) ConnectStatus.Idle else ConnectStatus.InsecurePage

    var status by mutableStateOf(idle)
        private set
    var passwordPrompt by mutableStateOf<PasswordPrompt?>(null)
        private set
    private var job: Job? = null

    /** 握手完成、媒体连接还没建好的会话：这时取消要把它结束掉。 */
    private var negotiating: RemoteSession? = null

    /** 用户改了输入框：上次的失败原因不再相关。 */
    fun clearResult() {
        if (!status.inProgress) status = idle
    }

    /** 会话结束后回到首页，说明原因。 */
    fun report(result: ConnectStatus) {
        if (!status.inProgress) status = result
    }

    fun cancel() {
        job?.cancel()
        job = null
        passwordPrompt = null
        negotiating?.close()
        negotiating = null
        status = idle
    }

    fun dismissPassword() {
        passwordPrompt = null
    }

    fun connect(request: ConnectRequest) {
        if (status.inProgress) return
        passwordPrompt = null
        if (!context.secureContext) {
            status = ConnectStatus.InsecurePage
            return
        }
        if (!services.canConnect) {
            status = if (services.webRtcDisabled) ConnectStatus.WebRtcDisabled else ConnectStatus.Unsupported
            return
        }
        val lanDevices = context.lanDevices()
        // 粘贴的连接信息带着密码时按密码连，否则对方信任本机就免密。
        val trustedHost = if (request.password == null) trustedHostFor(request.target, context.trustedHosts(), lanDevices) else null
        // 强制中继：不管对方在不在局域网里，都按设备码经服务器连。
        val relayOnly = context.settings().relayOnly
        val relayTarget = if (relayOnly) relayTarget(request.target, trustedHost, lanDevices) else null
        if (relayOnly) {
            val problem =
                when {
                    relayTarget == null -> ConnectStatus.RelayOnly
                    context.localStatus().connection != ServerConnection.ONLINE -> ConnectStatus.NotConnected
                    !services.hasRelay -> ConnectStatus.NoRelay
                    else -> null
                }
            if (problem != null) {
                status = problem
                return
            }
        }
        // null：经服务器（先查找对方）；否则局域网直连。
        val route = lanRoute(request.target, lanDevices)
        val password = request.password
        run(ConnectStatus.Resolving) {
            when {
                relayTarget != null -> {
                    resolveRelay(request, relayTarget, trustedHost)
                }

                trustedHost != null -> {
                    connectTrusted(request, trustedHost)
                }

                route == null -> {
                    resolveRelay(request, (request.target as ConnectTarget.Device).deviceId, null)
                }

                password != null -> {
                    connectLan(request, route, password)
                }

                else -> {
                    ask(PasswordPrompt(request, route))
                }
            }
        }
    }

    /** 用户输入了密码。 */
    fun authenticate(password: String) {
        val prompt = passwordPrompt ?: return
        passwordPrompt = null
        val route = prompt.route
        run(if (route is Route.Lan) ConnectStatus.Resolving else ConnectStatus.Authenticating) {
            when (route) {
                is Route.Relay -> finish(prompt.request, relay(prompt.request, route, Credential.Password(password)))
                is Route.Lan -> connectLan(prompt.request, route, password)
            }
        }
    }

    private fun run(
        first: ConnectStatus,
        block: suspend () -> ConnectStatus,
    ) {
        status = first
        job = context.scope.launch { status = block() }
    }

    private fun ask(prompt: PasswordPrompt): ConnectStatus {
        passwordPrompt = prompt
        return ConnectStatus.Idle
    }

    /** 握手在后台线程回调进度，切回界面协程再改状态。 */
    private fun onStage(stage: HandshakeStage) {
        context.scope.launch {
            if (!status.inProgress) return@launch
            status =
                when (stage) {
                    HandshakeStage.AUTHENTICATING -> ConnectStatus.Authenticating
                    HandshakeStage.AWAITING_APPROVAL -> ConnectStatus.AwaitingApproval
                }
        }
    }

    private fun lanRoute(
        target: ConnectTarget,
        lanDevices: List<LanDevice>,
    ): Route.Lan? =
        when (target) {
            is ConnectTarget.Trusted -> {
                null
            }

            is ConnectTarget.Lan -> {
                Route.Lan(target.address, target.fingerprint, fallback = null)
            }

            is ConnectTarget.Device -> {
                // 设备码对应的设备就在局域网里：直连，不经服务器；粘贴的连接信息带了地址时先试它。
                val nearby = lanDevices.firstOrNull { it.deviceId == target.deviceId }
                when {
                    nearby != null -> Route.Lan(nearby.address, nearby.fingerprint, fallback = target.deviceId)
                    target.lanHint != null -> Route.Lan(target.lanHint, null, fallback = target.deviceId)
                    else -> null
                }
            }
        }

    private suspend fun relay(
        request: ConnectRequest,
        route: Route.Relay,
        credential: Credential,
    ): HandshakeOutcome {
        val platform = (credential as? Credential.Trusted)?.host?.platform ?: request.peerPlatform
        return services.connect(route.deviceId, route.publicKey, credential, request.purpose, platform, ::onStage)
    }

    /** 经服务器：查找对方 → 输入临时密码（粘贴过、或对方信任本机时不问）→ 握手 → 等待对方接受。 */
    private suspend fun resolveRelay(
        request: ConnectRequest,
        deviceId: DeviceId,
        trustedHost: TrustedHost?,
    ): ConnectStatus =
        when (val result = services.lookup(deviceId)) {
            is LookupResult.Online -> {
                val route = result.publicKey?.let { Route.Relay(deviceId, it) }
                val password = request.password
                when {
                    route == null -> {
                        ConnectStatus.Failed
                    }

                    password != null -> {
                        status = ConnectStatus.Authenticating
                        finish(request, relay(request, route, Credential.Password(password)))
                    }

                    trustedHost != null -> {
                        status = ConnectStatus.Authenticating
                        finishTrusted(request, route, trustedHost, relay(request, route, Credential.Trusted(trustedHost)))
                    }

                    else -> {
                        ask(PasswordPrompt(request, route))
                    }
                }
            }

            LookupResult.Offline, LookupResult.TimedOut -> {
                if (context.localStatus().publicServers.isEmpty()) ConnectStatus.PeerOffline else ConnectStatus.PeerNotFound
            }

            LookupResult.NotConnected -> {
                ConnectStatus.NotConnected
            }

            is LookupResult.Failed -> {
                ConnectStatus.Failed
            }
        }

    /** 局域网直连（docs/03 §10）：连不上且还知道设备码时改经服务器。 */
    private suspend fun connectLan(
        request: ConnectRequest,
        route: Route.Lan,
        password: String,
    ): ConnectStatus {
        val credential = Credential.Password(password)
        return when (val result = services.connectLan(route.address, route.fingerprint, credential, request.purpose, ::onStage)) {
            is LanConnectResult.Done -> {
                finish(request, result.outcome)
            }

            LanConnectResult.Unreachable -> {
                val fallback = route.fallback ?: return ConnectStatus.LanUnreachable
                status = ConnectStatus.Resolving
                resolveRelay(request.copy(password = password), fallback, null)
            }
        }
    }

    /** 信任了本机的设备（docs/01 §7.3）：先直连，连不上再经服务器。没连服务器时不去查找，直接说明局域网里连不上。 */
    private suspend fun connectTrusted(
        request: ConnectRequest,
        host: TrustedHost,
    ): ConnectStatus {
        val deviceId = host.deviceId?.takeIf { context.localStatus().connection == ServerConnection.ONLINE }
        for (address in host.lanAddresses(context.lanDevices())) {
            val result = services.connectLan(address, host.fingerprint, Credential.Trusted(host), request.purpose, ::onStage)
            if (result is LanConnectResult.Done) {
                return finishTrusted(request, Route.Lan(address, host.fingerprint, fallback = deviceId), host, result.outcome)
            }
        }
        if (deviceId == null) return ConnectStatus.LanUnreachable
        status = ConnectStatus.Resolving
        return resolveRelay(request, deviceId, host)
    }

    /** 免密连接的结果：对方已经取消了信任（或装的是不支持免密的旧版本）时改问密码，其余与口令连接相同。 */
    private suspend fun finishTrusted(
        request: ConnectRequest,
        route: Route,
        host: TrustedHost,
        outcome: HandshakeOutcome,
    ): ConnectStatus {
        val refused = (outcome as? HandshakeOutcome.Failed)?.rejectReason
        return if (refused == RejectReason.NOT_TRUSTED || refused == RejectReason.NOT_ALLOWED) {
            // 对方从没说过信任本机时只是试一下，不提“取消了信任”。
            ask(PasswordPrompt(request, route, trustRefused = host.confirmed))
        } else {
            finish(request, outcome)
        }
    }

    private suspend fun finish(
        request: ConnectRequest,
        outcome: HandshakeOutcome,
    ): ConnectStatus {
        if (outcome is HandshakeOutcome.Failed) return ConnectStatus.Ended(outcome.reason, outcome.rejectReason, outcome.retryAfterSeconds)
        val secure = (outcome as HandshakeOutcome.Established).session
        val session = RemoteSession(request, secure, services.openLink(secure), context.filesHost, context.scope)
        if (request.purpose == ConnectPurpose.FILES && SessionPermission.FILE_TRANSFER !in secure.granted) {
            session.close()
            return ConnectStatus.FilesUnavailable
        }
        context.settings().run { session.link?.setQuality(qualityMode, maxFps, codecPreference) }
        return open(session)
    }

    /**
     * 等媒体连接建好再交出去，连接过程在同一个画面里走完；迟迟连不上时也交出去，会话页会显示安全码与原因。
     */
    private suspend fun open(session: RemoteSession): ConnectStatus {
        negotiating = session
        status = ConnectStatus.Negotiating
        try {
            withTimeoutOrNull(HANDOFF_MILLIS) { session.link?.state?.first { it !is LinkState.Connecting } }
        } catch (e: CancellationException) {
            session.close()
            throw e
        }
        negotiating = null
        session.secure.ended.value
            ?.let { return endedStatus(session, it) }
        onEstablished(session)
        return ConnectStatus.Idle
    }

    /** 公共服务器只管牵线：找到了对方却从来没有连上，多半是两边的 NAT 打不通，告诉用户可以怎么办。 */
    fun endedStatus(
        session: RemoteSession,
        reason: CloseReason,
    ): ConnectStatus {
        val blocked =
            reason == CloseReason.NETWORK_FAILED && !session.everConnected && !services.hasRelay &&
                context.localStatus().publicServers.isNotEmpty() && session.secure.peer.address is PeerAddress.Relay
        return if (blocked) ConnectStatus.NoDirectPath else ConnectStatus.Ended(reason)
    }

    private companion object {
        /** 握手完成后最多等多久媒体连接，之后先切过去。 */
        const val HANDOFF_MILLIS = 1_500L
    }
}
