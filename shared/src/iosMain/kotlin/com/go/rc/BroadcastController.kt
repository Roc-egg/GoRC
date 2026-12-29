package com.go.rc

import com.go.rc.controlled.SharingApproval
import com.go.rc.controlled.SharingCommand
import com.go.rc.controlled.SharingStatus
import com.go.rc.core.crypto.IDENTITY_SECRET_NAME
import com.go.rc.core.log.Logger
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.LocalLink
import com.go.rc.core.signal.listeningLanNetwork
import com.go.rc.core.signal.serveLocalLink
import com.go.rc.core.storage.AppDirectories
import com.go.rc.core.storage.IosKeychain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.UIKit.UIDevice
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * 广播扩展的主体（iOS 27 以下，ADR-032），由 iosApp/BroadcastExtension/SampleHandler.swift 创建：装配与主应用相同的 [AppServices]，
 * 监听局域网、连接服务器、握手并推流；状态与确认请求经本机连接交给主应用。画面由 Swift 直接送进引擎，不经过这里。
 *
 * [onApprovalNeeded] 在有人请求查看时调用（参数为对方名称），扩展没有界面，由 Swift 发通知；[onStopRequested] 在用户从
 * 主应用里点“停止”时调用。
 */
class BroadcastController(
    private val onApprovalNeeded: (String) -> Unit,
    private val onStopRequested: () -> Unit,
) {
    private val log = Logger("share")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var services: AppServices? = null

    /** [onUnavailable]：主应用还没有准备好共用的数据（装完新版还没打开过、重签时没带上共享钥匙串），不能开始。 */
    fun start(onUnavailable: () -> Unit) {
        scope.launch {
            val shared = IosSharedData.open(own = null)
            // 身份只能由主应用创建：在这里新建会换掉本机身份，别人对本机的信任全部失效。
            if (shared == null || !IosKeychain.isShared(IDENTITY_SECRET_NAME)) {
                onUnavailable()
                return@launch
            }
            val created =
                AppServices(
                    AppEnvironment(
                        platform = DevicePlatform.IOS,
                        directories = AppDirectories(userDirectory(NSApplicationSupportDirectory), userDirectory(NSCachesDirectory)),
                        documents = shared.documents,
                        deviceName = UIDevice.currentDevice.name,
                        lanNetwork = listeningLanNetwork(),
                    ),
                )
            services = created
            launch { created.pendingApproval.collect { if (it != null) onApprovalNeeded(it.request.peerName) } }
            launch {
                try {
                    serveLocalLink(randomToken(), randomToken(), shared::publishLink) { serve(created, it) }
                } finally {
                    withContext(NonCancellable) { shared.publishLink(null) }
                }
            }
            created.prepareExtension()
            log.i { "屏幕共享已就绪" }
            // 用的是同一个设备身份，登录会顶掉主应用的连接；先让它经那条连接把“换到哪里”告诉对方。
            delay(SIGNAL_DELAY_MILLIS)
            created.reloadStored()
        }
    }

    fun finish() {
        scope.cancel()
        services?.close()
        services = null
    }

    /** 每次共享重新生成；[Uuid.random] 用系统的安全随机数。 */
    @OptIn(ExperimentalUuidApi::class)
    private fun randomToken(): String = Uuid.random().toHexString() + Uuid.random().toHexString()

    private suspend fun serve(
        services: AppServices,
        connection: LocalLink,
    ) = coroutineScope {
        val updates =
            launch { services.sharingStatus().collect { connection.send(SharingJson.encodeToString(SharingStatus.serializer(), it)) } }
        connection.incoming.collect { handle(services, SharingJson.decodeFromString(SharingCommand.serializer(), it)) }
        updates.cancel()
    }

    private suspend fun handle(
        services: AppServices,
        command: SharingCommand,
    ) {
        when (command) {
            SharingCommand.RefreshPassword -> {
                services.refreshTemporaryPassword()
            }

            is SharingCommand.Expect -> {
                services.expectController(command.publicKey, command.permissions)
            }

            SharingCommand.Disconnect -> {
                services.controlledSession.value?.close()
            }

            SharingCommand.Stop -> {
                onStopRequested()
            }

            SharingCommand.Reload -> {
                services.reloadStored()
            }

            is SharingCommand.Answer -> {
                val pending = services.pendingApproval.value?.takeIf { it.request.sessionId == command.sessionId } ?: return
                val permissions = command.permissions
                if (permissions == null) pending.decline() else pending.accept(permissions, command.trustDevice)
            }
        }
    }
}

private const val SIGNAL_DELAY_MILLIS = 4_000L

private fun AppServices.sharingStatus(): Flow<SharingStatus> =
    combine(
        temporaryPassword,
        localDeviceStatus,
        controlledSession,
        pendingApproval,
        expectedController,
    ) { password, local, session, approval, expecting ->
        SharingStatus(
            password = password,
            deviceId = local.deviceId?.toString(),
            lanAddress = local.lanAddress?.toString(),
            connection = local.connection.name,
            peerName = session?.peer?.name,
            approval = approval?.let(SharingApproval::of),
            expecting = expecting,
            publicServers = local.publicServers,
        )
    }.distinctUntilChanged()
