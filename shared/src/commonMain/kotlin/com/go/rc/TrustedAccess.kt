package com.go.rc

import com.go.rc.core.session.handshake.TrustGrant
import com.go.rc.core.session.handshake.TrustedControllers
import com.go.rc.core.session.handshake.VerifiedPeer
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.TrustedController
import com.go.rc.data.TrustedDevicesRepository
import com.go.rc.data.TrustedHost
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** 主控端用什么向对方证明自己。 */
internal sealed interface Credential {
    class Password(
        val value: String,
    ) : Credential

    /** 对方信任了本机：用身份密钥免密连接（docs/03 §6.4），只认保存的那个公钥。 */
    class Trusted(
        val host: TrustedHost,
    ) : Credential

    /** 对方刚刚同意、换了一个进程接手会话（ADR-032）：同样免密，只认刚才那个身份公钥。 */
    class Approved(
        val publicKey: String,
    ) : Credential
}

/** 被控端握手用的信任关系，读写存储里的记录（docs/03 §6.4）。 */
internal class StoredTrustedControllers(
    private val repository: TrustedDevicesRepository,
) : TrustedControllers {
    override suspend fun find(publicKey: ByteArray): TrustGrant? =
        repository.controller(encodePublicKey(publicKey))?.let { TrustGrant(it.reviewed, it.granted) }

    override suspend fun remember(
        peer: VerifiedPeer,
        grant: TrustGrant,
    ): Boolean =
        repository.rememberController(
            TrustedController(
                publicKey = encodePublicKey(peer.publicKey),
                name = peer.name.take(MAX_TRUSTED_NAME_LENGTH),
                platform = peer.platform,
                reviewed = grant.reviewed,
                granted = grant.granted,
                lastConnectedAtMillis = nowMillis(),
            ),
        )
}

/**
 * [target] 是不是信任了本机的设备：从“信任的设备”里选的直接就是；局域网设备按发现列表里的身份指纹认，设备码按记录里的认。
 * 只决定要不要尝试免密连接，对方是不是那台设备由握手验证。
 */
internal fun trustedHostFor(
    target: ConnectTarget,
    hosts: List<TrustedHost>,
    lanDevices: List<LanDevice>,
): TrustedHost? =
    when (target) {
        is ConnectTarget.Trusted -> {
            target.host
        }

        is ConnectTarget.Lan -> {
            val fingerprint = target.fingerprint ?: lanDevices.firstOrNull { it.address == target.address }?.fingerprint
            hosts.firstOrNull { it.fingerprint == fingerprint }
        }

        is ConnectTarget.Device -> {
            hosts.firstOrNull { it.deviceId == target.deviceId }
        }
    }

/**
 * 直连这台设备时依次尝试的局域网地址：先是发现列表里的（对方可能换了 IP），再是上次连上的。两个都试是因为对方有多块网卡
 * 或开着 VPN 时，它发布的地址本机不一定到得了；连上后握手会核对身份，地址上换了别的设备也不会连错。
 */
internal fun TrustedHost.lanAddresses(lanDevices: List<LanDevice>): List<LanAddress> =
    listOfNotNull(
        lanDevices.firstOrNull { it.fingerprint == fingerprint }?.address,
        lanAddress?.let(LanAddress::parse),
    ).distinct()

@OptIn(ExperimentalTime::class)
internal fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

@OptIn(ExperimentalEncodingApi::class)
internal fun encodePublicKey(key: ByteArray): String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(key)

/** 32 字节的身份公钥；格式不对返回 null。 */
@OptIn(ExperimentalEncodingApi::class)
internal fun decodePublicKey(text: String): ByteArray? =
    try {
        Base64.UrlSafe
            .withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
            .decode(text)
            .takeIf { it.size == PUBLIC_KEY_SIZE }
    } catch (_: IllegalArgumentException) {
        null
    }

private const val PUBLIC_KEY_SIZE = 32

/** 名称是对方自报的，保存时截断，免得一个超长名称撑坏列表。 */
internal const val MAX_TRUSTED_NAME_LENGTH = 60
