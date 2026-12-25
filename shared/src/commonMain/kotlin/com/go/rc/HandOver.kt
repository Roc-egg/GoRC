package com.go.rc

import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.TrustGrant
import com.go.rc.core.session.handshake.TrustedControllers
import com.go.rc.core.session.handshake.VerifiedPeer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 广播扩展里：主应用已经让用户接受过、马上会重连过来的主控端（ADR-032）。它凭身份私钥证明自己就是那一台，不用再输密码、也不再
 * 确认；只能用一次，不等于信任它。
 */
internal class ExpectedController {
    private val mutablePublicKey = MutableStateFlow<String?>(null)
    private var grant: TrustGrant? = null

    /** 正在等的身份公钥（base64url）；主应用看到它才让对方重连。 */
    val publicKey: StateFlow<String?> = mutablePublicKey.asStateFlow()

    fun expect(
        key: String,
        grant: TrustGrant,
    ) {
        this.grant = grant
        mutablePublicKey.value = key
    }

    fun grantFor(key: String): TrustGrant? = grant?.takeIf { mutablePublicKey.value == key }

    /** 认证通过后调用一次：是等的那一台就返回 true，之后不再认它。 */
    fun consume(key: String): Boolean {
        var matched = false
        mutablePublicKey.update { current ->
            matched = current == key
            if (matched) null else current
        }
        return matched
    }
}

/** 在保存的信任关系之外，也认 [expected]；但不会因此把它存成信任的设备。 */
internal class ExpectingControllers(
    private val stored: TrustedControllers,
    private val expected: ExpectedController,
) : TrustedControllers {
    override suspend fun find(publicKey: ByteArray): TrustGrant? = expected.grantFor(encodePublicKey(publicKey)) ?: stored.find(publicKey)

    override suspend fun remember(
        peer: VerifiedPeer,
        grant: TrustGrant,
    ): Boolean = if (stored.find(peer.publicKey) == null) false else stored.remember(peer, grant)
}

/**
 * 主控端：对方答复“已同意，换一个进程接手”时（[HandshakeOutcome.Failed.movedTo]），用 [reconnect] 重连到接手的进程。
 * 它刚刚启动，可能还没开始监听、也可能还没连上服务器，所以在 [timeoutMillis] 内反复试；[reconnect] 返回 null 表示还连不上。
 */
internal suspend fun followHandOver(
    outcome: HandshakeOutcome,
    timeoutMillis: Long = HAND_OVER_TIMEOUT_MILLIS,
    reconnect: suspend (port: Int) -> HandshakeOutcome?,
): HandshakeOutcome {
    val port = (outcome as? HandshakeOutcome.Failed)?.movedTo ?: return outcome
    var last: HandshakeOutcome? = null
    return withTimeoutOrNull(timeoutMillis) {
        while (true) {
            val next = reconnect(port)
            if (next is HandshakeOutcome.Established) return@withTimeoutOrNull next
            // 用户改了主意，再试也没有意义；其余多半是接手的进程还没准备好。
            if ((next as? HandshakeOutcome.Failed)?.rejectReason == RejectReason.USER_DECLINED) return@withTimeoutOrNull next
            if (next != null) last = next
            delay(HAND_OVER_RETRY_MILLIS)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    } ?: last ?: outcome
}

private const val HAND_OVER_TIMEOUT_MILLIS = 20_000L
private const val HAND_OVER_RETRY_MILLIS = 600L
