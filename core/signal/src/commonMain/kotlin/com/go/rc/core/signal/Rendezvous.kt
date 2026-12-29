package com.go.rc.core.signal

import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.PeerMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 跨网络时按设备码找到对方、交换握手消息的途径：自建的信令服务器（[SignalClient]），
 * 或第三方公共服务器（[PublicSignalClient]，ADR-040）。
 */
interface Rendezvous {
    val state: StateFlow<SignalState>

    /** 本机的设备码；两种途径的号码不同。 */
    val deviceId: StateFlow<DeviceId?>

    /** 收到的对端消息。 */
    val relays: SharedFlow<IncomingRelay>

    suspend fun lookup(target: DeviceId): LookupResult

    /** @throws IllegalArgumentException 消息编码后超过 64 KiB。 */
    suspend fun sendRelay(
        to: DeviceId,
        message: PeerMessage,
    ): Boolean

    fun stop()
}

/**
 * 同一时间只用一种途径（填了自己的服务器就不连公共服务器），上层始终面对同一个对象，不用关心换没换。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchingRendezvous(
    private val server: SignalClient,
    /** 没有加密原语的环境为 null，只能用自己的服务器。 */
    private val public: PublicSignalClient?,
    scope: CoroutineScope,
) : Rendezvous {
    private val current = MutableStateFlow<Rendezvous?>(null)

    override val state: StateFlow<SignalState> =
        current.flatMapLatest { it?.state ?: flowOf(SignalState.Idle) }.stateIn(scope, SharingStarted.Eagerly, SignalState.Idle)

    override val deviceId: StateFlow<DeviceId?> =
        current.flatMapLatest { it?.deviceId ?: flowOf(null) }.stateIn(scope, SharingStarted.Eagerly, null)

    private val mutableRelays = MutableSharedFlow<IncomingRelay>(extraBufferCapacity = 64)
    override val relays: SharedFlow<IncomingRelay> = mutableRelays.asSharedFlow()

    /** 公共服务器各自的连接状态，设置页显示；没有在用时为空。 */
    val publicLinks: StateFlow<Map<String, PublicLinkState>> = public?.links ?: MutableStateFlow(emptyMap())

    init {
        // 停用的那个不会再收到消息，两路合并不会混。
        scope.launch { server.relays.collect(mutableRelays::emit) }
        public?.let { scope.launch { it.relays.collect(mutableRelays::emit) } }
    }

    fun useServer(address: String) {
        public?.stop()
        server.start(address)
        current.value = server
    }

    fun usePublic(config: PublicSignalConfig) {
        server.stop()
        public?.start(config)
        current.value = public
    }

    override suspend fun lookup(target: DeviceId): LookupResult = current.value?.lookup(target) ?: LookupResult.NotConnected

    override suspend fun sendRelay(
        to: DeviceId,
        message: PeerMessage,
    ): Boolean = current.value?.sendRelay(to, message) ?: false

    override fun stop() {
        current.value = null
        server.stop()
        public?.stop()
    }
}
