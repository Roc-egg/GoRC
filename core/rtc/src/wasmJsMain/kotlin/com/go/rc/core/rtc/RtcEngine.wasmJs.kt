package com.go.rc.core.rtc

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.DataChannelSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.js.Promise

/**
 * Web 主控端的 WebRTC（B8，docs/02 §3.6）：浏览器的 RTCPeerConnection。没有 RTCPeerConnection 的环境（Node.js 测试）
 * 返回 null。浏览器是单线程的，所有回调都在主线程上，与会话层的协程同一线程。
 */
actual fun platformRtcEngine(): RtcEngine? = if (jsHasWebRtc()) BrowserRtcEngine else null

internal object BrowserRtcEngine : RtcEngine {
    override fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer {
        if (config.role != PeerRole.CONTROLLER) throw RtcException("Web 只做主控端")
        return BrowserRtcPeer(config, listener)
    }

    override fun screenCapturePermission(request: Boolean): Boolean? = null

    override val inputInjector: InputInjector? = null

    override fun displays(): List<DisplayDescriptor> = emptyList()

    override val cursorReader: CursorReader? = null

    /** performance.now() 是单调时钟（毫秒，带小数），与 clock-ping 的要求一致（docs/03 §9.2）。 */
    override fun clockMicros(): Long = (jsPerformanceNow() * MICROS_PER_MILLI).toLong()

    private const val MICROS_PER_MILLI = 1000.0
}

/**
 * 一条浏览器对端连接（只做主控端）。与原生引擎的约定相同：5 条预协商数据通道（固定 id，不经 DCEP）、recvonly 的 H.264
 * 视频；offer 里 H.264（packetization-mode=1）排在最前，被控端按顺序挑第一个可用的。
 *
 * 画面不经过 Kotlin：远端视频轨的 MediaStream 交给 [attachVideo] 传入的 `<video>` 元素。
 *
 * DTLS 指纹（docs/03 §6.6）：浏览器按 JSEP 强制要求对方证书与远端描述里的 a=fingerprint 一致，不一致就建不起连接；
 * 远端描述又来自已认证的加密通道。所以连上之后 [remoteFingerprint] 返回远端描述里的指纹，就是对方实际出示的证书指纹。
 */
class BrowserRtcPeer internal constructor(
    config: PeerConfig,
    private val listener: PeerListener,
) : RtcPeer {
    private val pc: JsAny = jsNewPeerConnection(iceServersJson(config), config.iceTransportPolicy == IceTransportPolicy.RELAY_ONLY)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val channels: Map<DataChannelSpec, BrowserDataChannel> =
        DataChannelSpec.entries.associateWith { spec ->
            BrowserDataChannel(spec, jsCreateChannel(pc, spec.label, spec.streamId, spec.ordered, spec.maxRetransmits ?: -1))
        }
    private var closed = false
    private var remoteDescriptionSet = false
    private val pendingCandidates = mutableListOf<Pair<String, String>>()
    private var stream: JsAny? = null
    private var videoElement: JsAny? = null

    /** 播放声音的 `<audio>`，不放进页面；会话没有授予声音时为 null。 */
    private val audioElement: JsAny? = if (config.audio) jsNewAudio() else null
    private var stats = VideoStats()
    private var details = VideoDetails()
    private var path: ConnectionPath? = null

    init {
        jsAddVideoReceiver(pc)
        audioElement?.let { jsAddAudioReceiver(pc, it) }
        jsOnTrack(pc) { mediaStream ->
            if (closed) return@jsOnTrack
            stream = mediaStream
            videoElement?.let { jsSetSource(it, mediaStream) }
        }
        jsOnIceCandidate(pc) { candidate, mid ->
            if (!closed && candidate.isNotEmpty()) listener.onLocalCandidate(candidate, mid)
        }
        jsOnConnectionState(pc) { state ->
            if (closed) return@jsOnConnectionState
            listener.onStateChanged(peerState(state))
        }
        // 统计与链路类型只有异步的 getStats()：每秒取一次，缓存给同步的 videoStats() 与界面。
        scope.launch {
            while (isActive) {
                delay(STATS_INTERVAL_MILLIS)
                if (closed) break
                refreshStats()
            }
        }
    }

    override suspend fun createOffer(): String = jsCreateOffer(pc).await<JsString>().toString()

    override suspend fun createAnswer(remoteOffer: String): String = throw RtcException("Web 只做主控端")

    override suspend fun setRemoteAnswer(answer: String) {
        try {
            jsSetRemoteAnswer(pc, answer).await<JsAny?>()
        } catch (e: Throwable) {
            throw RtcException("远端 answer 无法设置", e)
        }
        remoteDescriptionSet = true
        pendingCandidates.forEach { (candidate, mid) -> jsAddCandidate(pc, candidate, mid) }
        pendingCandidates.clear()
    }

    /** 远端描述设置前浏览器不接受候选，先暂存（与原生引擎的语义一致：到达先后不影响结果）。 */
    override fun addRemoteCandidate(
        candidate: String,
        mid: String,
    ) {
        if (closed) return
        if (remoteDescriptionSet) jsAddCandidate(pc, candidate, mid) else pendingCandidates += candidate to mid
    }

    override fun openChannel(spec: DataChannelSpec): RtcDataChannel = channels.getValue(spec)

    override fun remoteFingerprint(): String? {
        if (closed || jsConnectionState(pc) != "connected") return null
        val sdp = jsRemoteSdp(pc) ?: return null
        return FINGERPRINT
            .find(sdp)
            ?.groupValues
            ?.get(1)
            ?.trim()
    }

    override fun startVideoSender(config: VideoSenderConfig): VideoStartResult = VideoStartResult.NOT_SUPPORTED

    override fun stopVideoSender() = Unit

    override fun requestKeyframe() = Unit

    override fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ): Boolean = false

    override fun videoSenderState(): VideoSenderState? = null

    override fun selectVideoSenderDisplay(displayId: Long): Boolean = false

    override fun showVideoSenderCursor(show: Boolean): Boolean = false

    /** 浏览器收到视频轨就开始解码，这里不需要做什么。 */
    override fun startVideoReceiver(): VideoStartResult = if (closed) VideoStartResult.FAILED else VideoStartResult.STARTED

    /** Web 没有原生图层句柄：画面经 [attachVideo] 交给 `<video>` 元素。 */
    override fun setVideoRenderTarget(renderTarget: Long): VideoStartResult = startVideoReceiver()

    override fun stopVideoReceiver() = Unit

    /** 点“连接”就是用户操作过页面，浏览器允许出声；静音时被控端停发，这里也停下，不留着没用的播放。 */
    override fun startAudioReceiver(output: AudioOutput): AudioStartResult {
        val element = audioElement?.takeIf { !closed } ?: return AudioStartResult.FAILED
        jsPlay(element, on = true)
        return AudioStartResult.STARTED
    }

    override fun stopAudioReceiver() {
        audioElement?.let { jsPlay(it, on = false) }
    }

    override fun videoStats(): VideoStats = stats

    override fun videoDetails(): VideoDetails = details

    /** 浏览器的采集时刻换算（requestVideoFrameCallback 的 captureTime）还没有接入，统计里不显示延迟。 */
    override fun videoLatency(): VideoLatency? = null

    /** 浏览器只做主控端：由它回传输层反馈，估计在被控端做。 */
    override fun networkState(): NetworkState? = null

    /** 把远端画面交给 `<video>` 元素；null 为摘下。画面组件出现、消失时调用。 */
    fun attachVideo(element: JsAny?) {
        videoElement?.let { if (it != element) jsSetSource(it, null) }
        videoElement = element
        if (element != null) jsSetSource(element, stream)
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        channels.values.forEach { it.close() }
        videoElement?.let { jsSetSource(it, null) }
        videoElement = null
        stream = null
        audioElement?.let { jsPlay(it, on = false) }
        jsClose(pc)
    }

    private suspend fun refreshStats() {
        val report =
            try {
                jsVideoStats(pc).await<JsAny>()
            } catch (e: Throwable) {
                return
            }
        if (closed) return
        stats =
            VideoStats(
                framesReceived = jsNumber(report, "framesReceived").toLong(),
                framesDecoded = jsNumber(report, "framesDecoded").toLong(),
                framesDropped = jsNumber(report, "framesDropped").toLong(),
                width = jsNumber(report, "width").toInt(),
                height = jsNumber(report, "height").toInt(),
            )
        // 浏览器出于隐私考虑多半不给解码器的情况，没有就不显示。
        val hardware = jsString(report, "hardware").toBooleanStrictOrNull()
        val name = jsString(report, "decoder")
        details =
            VideoDetails(
                decoder = if (hardware == null && name.isEmpty()) null else CodecDetails(hardware, name),
                bytesReceived = jsNumber(report, "bytesReceived").toLong(),
            )
        val newPath =
            when (jsString(report, "candidateType")) {
                "host" -> ConnectionPath.LAN_DIRECT
                "srflx", "prflx" -> ConnectionPath.P2P
                "relay" -> ConnectionPath.RELAY
                else -> null
            }
        if (newPath != null && newPath != path) {
            path = newPath
            listener.onPathChanged(newPath)
        }
    }

    private companion object {
        const val STATS_INTERVAL_MILLIS = 1000L
        val FINGERPRINT = Regex("a=fingerprint:(sha-256 [0-9A-Fa-f:]+)")

        fun peerState(state: String): PeerState =
            when (state) {
                "new" -> PeerState.NEW
                "connecting" -> PeerState.CONNECTING
                "connected" -> PeerState.CONNECTED
                "disconnected" -> PeerState.DISCONNECTED
                "failed" -> PeerState.FAILED
                else -> PeerState.CLOSED
            }

        /** RTCIceServer 列表的 JSON（地址、用户名、密码），在 JS 里 JSON.parse。 */
        fun iceServersJson(config: PeerConfig): String =
            config.iceServers.joinToString(prefix = "[", postfix = "]") { server ->
                buildString {
                    append("{\"urls\":")
                    append(server.urls.joinToString(prefix = "[", postfix = "]") { jsonString(it) })
                    server.username?.let { append(",\"username\":").append(jsonString(it)) }
                    server.credential?.let { append(",\"credential\":").append(jsonString(it)) }
                    append('}')
                }
            }

        fun jsonString(value: String): String =
            buildString {
                append('"')
                for (c in value) {
                    when {
                        c == '"' -> append("\\\"")
                        c == '\\' -> append("\\\\")
                        c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                        else -> append(c)
                    }
                }
                append('"')
            }
    }
}

/** 预协商的浏览器数据通道。消息回调在主线程上。 */
internal class BrowserDataChannel(
    override val spec: DataChannelSpec,
    private val channel: JsAny,
) : RtcDataChannel {
    private var listener: DataChannelListener? = null

    init {
        jsOnChannelEvents(
            channel,
            onOpen = { listener?.onOpen() },
            onText = { text -> listener?.onText(text) },
            onBinary = { data -> listener?.onBinary(data.toByteArray()) },
            onClose = { listener?.onClosed() },
        )
    }

    override val bufferedAmount: Long get() = jsNumber(channel, "bufferedAmount").toLong()

    override fun send(bytes: ByteArray): Boolean = jsChannelSend(channel, bytes.toUint8Array())

    override fun send(text: String): Boolean = jsChannelSend(channel, text.toJsString())

    override fun setListener(listener: DataChannelListener?) {
        this.listener = listener
        if (listener != null && jsString(channel, "readyState") == "open") listener.onOpen()
    }

    override fun close() {
        listener = null
    }
}

// ---- 浏览器 API 片段（js() 里只能引用参数与全局变量）----

private fun jsHasWebRtc(): Boolean = js("typeof globalThis.RTCPeerConnection === 'function'")

private fun jsPerformanceNow(): Double = js("globalThis.performance.now()")

private fun jsNewPeerConnection(
    iceServersJson: String,
    relayOnly: Boolean,
): JsAny =
    js(
        """new RTCPeerConnection({
        iceServers: JSON.parse(iceServersJson),
        iceTransportPolicy: relayOnly ? 'relay' : 'all',
        bundlePolicy: 'max-bundle',
    })""",
    )

/** maxRetransmits < 0 表示可靠传输。 */
private fun jsCreateChannel(
    pc: JsAny,
    label: String,
    id: Int,
    ordered: Boolean,
    maxRetransmits: Int,
): JsAny =
    js(
        """{
        const options = { negotiated: true, id: id, ordered: ordered };
        if (maxRetransmits >= 0) options.maxRetransmits = maxRetransmits;
        const channel = pc.createDataChannel(label, options);
        channel.binaryType = 'arraybuffer';
        return channel;
    }""",
    )

// recvonly 视频：H.264 且 packetization-mode=1 的排最前（被控端挑第一个可用的），其余保留作兜底。
// jitterBufferTarget = 0：远程桌面不需要为平滑播放攒缓冲（docs/04 §8）。
private fun jsAddVideoReceiver(pc: JsAny): Unit =
    js(
        """{
        const transceiver = pc.addTransceiver('video', { direction: 'recvonly' });
        try {
            const caps = RTCRtpReceiver.getCapabilities('video');
            if (caps && transceiver.setCodecPreferences) {
                const isH264 = (c) => c.mimeType.toLowerCase() === 'video/h264';
                const nonInterleaved = (c) => isH264(c) && (c.sdpFmtpLine || '').includes('packetization-mode=1');
                const preferred = caps.codecs.filter(nonInterleaved);
                const rest = caps.codecs.filter((c) => !nonInterleaved(c));
                if (preferred.length > 0) transceiver.setCodecPreferences(preferred.concat(rest));
            }
        } catch (e) {}
        try { transceiver.receiver.jitterBufferTarget = 0; } catch (e) {}
    }""",
    )

private fun jsNewAudio(): JsAny = js("new Audio()")

private fun jsAddAudioReceiver(
    pc: JsAny,
    audio: JsAny,
): Unit =
    js(
        """{
        const transceiver = pc.addTransceiver('audio', { direction: 'recvonly' });
        audio.srcObject = new MediaStream([transceiver.receiver.track]);
    }""",
    )

private fun jsPlay(
    audio: JsAny,
    on: Boolean,
): Unit = js("{ if (on) audio.play().catch(() => {}); else audio.pause(); }")

private fun jsOnTrack(
    pc: JsAny,
    onStream: (JsAny) -> Unit,
): Unit =
    js(
        """pc.ontrack = (event) => {
        if (event.track.kind !== 'video') return;
        onStream(event.streams && event.streams[0] ? event.streams[0] : new MediaStream([event.track]));
    }""",
    )

private fun jsOnIceCandidate(
    pc: JsAny,
    onCandidate: (String, String) -> Unit,
): Unit =
    js(
        """pc.onicecandidate = (event) => {
        if (event.candidate && event.candidate.candidate) onCandidate(event.candidate.candidate, event.candidate.sdpMid || '');
    }""",
    )

private fun jsOnConnectionState(
    pc: JsAny,
    onState: (String) -> Unit,
): Unit = js("pc.onconnectionstatechange = () => onState(pc.connectionState)")

private fun jsConnectionState(pc: JsAny): String = js("pc.connectionState")

private fun jsCreateOffer(pc: JsAny): Promise<JsString> =
    js(
        """pc.createOffer().then((offer) => {
        // 浏览器默认按单声道解 Opus，要在自己的描述里写明立体声；写法不认得时原样用。
        const opus = offer.sdp.match(/a=rtpmap:(\d+) opus\/48000\/2/i);
        const stereo = opus ? offer.sdp.replace(new RegExp('(a=fmtp:' + opus[1] + ' [^\r\n]*)'), '$1;stereo=1') : offer.sdp;
        return pc.setLocalDescription({ type: 'offer', sdp: stereo }).catch(() => pc.setLocalDescription(offer));
    }).then(() => pc.localDescription.sdp)""",
    )

private fun jsSetRemoteAnswer(
    pc: JsAny,
    sdp: String,
): Promise<JsAny?> = js("pc.setRemoteDescription({ type: 'answer', sdp: sdp })")

/** 加不进去的候选（对方的 IPv6、浏览器不支持的 TCP 类型等）直接忽略，与原生引擎相同。 */
private fun jsAddCandidate(
    pc: JsAny,
    candidate: String,
    mid: String,
): Unit = js("pc.addIceCandidate({ candidate: candidate, sdpMid: mid }).catch(() => {})")

private fun jsRemoteSdp(pc: JsAny): String? = js("pc.remoteDescription ? pc.remoteDescription.sdp : null")

private fun jsClose(pc: JsAny): Unit = js("pc.close()")

private fun jsSetSource(
    video: JsAny,
    stream: JsAny?,
): Unit = js("{ if (video.srcObject !== stream) video.srcObject = stream; }")

// 汇总 getStats()：入站视频的帧数与尺寸，以及选中候选对的链路类型（docs/02 §5.1：任一方 relay 为中继，双方 host 为局域网，
// 其余为 P2P）。
private fun jsVideoStats(pc: JsAny): Promise<JsAny> =
    js(
        """pc.getStats().then((report) => {
        const out = { framesReceived: 0, framesDecoded: 0, framesDropped: 0, width: 0, height: 0, candidateType: '', bytesReceived: 0, decoder: '', hardware: '' };
        let pairId = null;
        report.forEach((s) => {
            if (s.type === 'inbound-rtp' && s.kind === 'video') {
                out.framesReceived = s.framesReceived || 0;
                out.framesDecoded = s.framesDecoded || 0;
                out.framesDropped = s.framesDropped || 0;
                out.width = s.frameWidth || 0;
                out.height = s.frameHeight || 0;
                out.bytesReceived = s.bytesReceived || 0;
                out.decoder = s.decoderImplementation || '';
                if (typeof s.powerEfficientDecoder === 'boolean') out.hardware = String(s.powerEfficientDecoder);
            }
            if (s.type === 'transport' && s.selectedCandidatePairId) pairId = s.selectedCandidatePairId;
        });
        if (!pairId) report.forEach((s) => { if (s.type === 'candidate-pair' && s.nominated && s.state === 'succeeded') pairId = s.id; });
        const pair = pairId ? report.get(pairId) : null;
        if (pair) {
            // prflx 还原成真实类型，规则与原生引擎相同（docs/02 §5.1）：同一方已知候选里地址与端口都对上的为准；
            // 来自私有地址、端口与这一方某个主机候选相同的按主机候选算（浏览器只公布默认路由网卡上的地址）。
            const isPrivate = (a) => /^(10\.|127\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.)/.test(a || '') || /^(::1$|f[cd]|fe[89ab])/i.test(a || '');
            const resolve = (selected, side) => {
                if (!selected) return '';
                if (selected.candidateType !== 'prflx') return selected.candidateType;
                let type = 'prflx';
                report.forEach((s) => {
                    if (s.type === side && s.candidateType !== 'prflx' && s.address === selected.address && s.port === selected.port) type = s.candidateType;
                });
                if (type === 'prflx' && isPrivate(selected.address)) {
                    report.forEach((s) => { if (s.type === side && s.candidateType === 'host' && s.port === selected.port) type = 'host'; });
                }
                return type;
            };
            const localType = resolve(report.get(pair.localCandidateId), 'local-candidate');
            const remoteType = resolve(report.get(pair.remoteCandidateId), 'remote-candidate');
            out.candidateType = (localType === 'relay' || remoteType === 'relay') ? 'relay'
                : (localType === 'host' && remoteType === 'host') ? 'host'
                : (localType && remoteType) ? 'srflx' : '';
        }
        return out;
    })""",
    )

private fun jsNumber(
    obj: JsAny,
    key: String,
): Double = js("Number(obj[key] || 0)")

private fun jsString(
    obj: JsAny,
    key: String,
): String = js("String(obj[key] || '')")

private fun jsOnChannelEvents(
    channel: JsAny,
    onOpen: () -> Unit,
    onText: (String) -> Unit,
    onBinary: (JsAny) -> Unit,
    onClose: () -> Unit,
): Unit =
    js(
        """{
        channel.onopen = () => onOpen();
        channel.onclose = () => onClose();
        channel.onmessage = (event) => {
            if (typeof event.data === 'string') onText(event.data);
            else onBinary(new Uint8Array(event.data));
        };
    }""",
    )

/** 通道没打开或发送失败（缓冲已满等）返回 false，消息丢弃。 */
private fun jsChannelSend(
    channel: JsAny,
    data: JsAny,
): Boolean = js("{ if (channel.readyState !== 'open') return false; try { channel.send(data); return true; } catch (e) { return false; } }")

private fun ByteArray.toUint8Array(): JsAny {
    val array = jsNewUint8Array(size)
    for (index in indices) jsSetByte(array, index, this[index].toInt() and 0xff)
    return array
}

private fun JsAny.toByteArray(): ByteArray = ByteArray(jsLength(this)) { jsGetByte(this, it).toByte() }

private fun jsNewUint8Array(size: Int): JsAny = js("new Uint8Array(size)")

private fun jsSetByte(
    array: JsAny,
    index: Int,
    value: Int,
): Unit = js("array[index] = value")

private fun jsGetByte(
    array: JsAny,
    index: Int,
): Int = js("array[index]")

private fun jsLength(array: JsAny): Int = js("array.length")
