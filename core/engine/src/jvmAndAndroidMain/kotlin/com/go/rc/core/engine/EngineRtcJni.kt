package com.go.rc.core.engine

/**
 * 对端连接与视频的 JNI 桥（native/engine/src/jni/rtc_jni.cpp），由 JNI_OnLoad 用 RegisterNatives 注册。
 * 类名、方法名和签名改动时两边必须同时改；Android 发布版的混淆规则见 androidApp/proguard-rules.pro。
 */
internal object EngineRtcJni {
    /** 成功时句柄写入 handleOut[0]。 */
    @JvmStatic external fun peerCreate(
        role: Int,
        iceUrls: Array<String>,
        iceUsernames: Array<String?>,
        iceCredentials: Array<String?>,
        icePolicy: Int,
        channelIds: IntArray,
        channelLabels: Array<String>,
        channelOrdered: BooleanArray,
        channelMaxRetransmits: IntArray,
        bindAddress: String?,
        callbacks: JniPeerCallbacks,
        handleOut: LongArray,
    ): Int

    /** 结果码写入 status[0]；成功时返回 SDP。 */
    @JvmStatic external fun peerCreateOffer(
        handle: Long,
        status: IntArray,
    ): String?

    @JvmStatic external fun peerCreateAnswer(
        handle: Long,
        offer: String,
        status: IntArray,
    ): String?

    @JvmStatic external fun peerSetRemoteAnswer(
        handle: Long,
        answer: String,
    ): Int

    @JvmStatic external fun peerAddRemoteCandidate(
        handle: Long,
        candidate: String,
        mid: String,
    ): Int

    @JvmStatic external fun peerRemoteFingerprint(
        handle: Long,
        status: IntArray,
    ): String?

    @JvmStatic external fun peerDestroy(handle: Long)

    @JvmStatic external fun channelSend(
        handle: Long,
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    ): Int

    /** ≥ 0 为字节数，< 0 为错误码。 */
    @JvmStatic external fun channelBufferedAmount(
        handle: Long,
        channelId: Int,
    ): Long

    @JvmStatic external fun videoSenderStart(
        handle: Long,
        source: Int,
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
        showCursor: Boolean,
    ): Int

    @JvmStatic external fun videoSenderStop(handle: Long): Int

    @JvmStatic external fun videoSenderRequestKeyframe(handle: Long): Int

    @JvmStatic external fun videoReceiverStart(
        handle: Long,
        renderTarget: Long,
    ): Int

    @JvmStatic external fun videoReceiverStop(handle: Long): Int

    /** out：framesSent、keyframesSent、framesReceived、framesDecoded、framesDropped、width、height。 */
    @JvmStatic external fun videoStats(
        handle: Long,
        out: LongArray,
    ): Int

    @JvmStatic external fun videoLatency(
        handle: Long,
        out: LongArray,
    ): Int

    /** out：encoderKind、encoderMicros、decoderKind、bytesReceived；names：编码器、解码器名称的 UTF-8 字节。 */
    @JvmStatic external fun videoDetails(
        handle: Long,
        out: LongArray,
        names: Array<ByteArray?>,
    ): Int

    /** out：availableKbps、rttMs、lossPermille。 */
    @JvmStatic external fun networkState(
        handle: Long,
        out: IntArray,
    ): Int

    @JvmStatic external fun clockNowMicros(): Long

    @JvmStatic external fun videoSenderSetTarget(
        handle: Long,
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ): Int

    /** out：sourceWidth、sourceHeight、refreshRate、width、height、fps、bitrateKbps。 */
    @JvmStatic external fun videoSenderState(
        handle: Long,
        out: IntArray,
    ): Int

    /**
     * 枚举显示器：ids 的长度即容量；每块在 ints 里占 7 个（x、y、width、height、refreshRate、scalePercent、primary），
     * 名称为 UTF-8 字节。返回总数（可能大于容量），< 0 为错误码。
     */
    @JvmStatic external fun displayList(
        ids: LongArray,
        ints: IntArray,
        names: Array<ByteArray?>,
    ): Int

    @JvmStatic external fun videoSenderSelectDisplay(
        handle: Long,
        displayId: Long,
    ): Int

    @JvmStatic external fun inputSetDisplay(displayId: Long): Int

    /** out：visible、x、y、shapeId（无符号 32 位按 Int 存放）。 */
    @JvmStatic external fun cursorState(
        displayId: Long,
        out: IntArray,
    ): Int

    /** 成功返回对象长度，失败返回错误码。 */
    @JvmStatic external fun cursorCopyShape(
        shapeId: Int,
        out: ByteArray,
    ): Int

    @JvmStatic external fun videoSenderShowCursor(
        handle: Long,
        show: Boolean,
    ): Int

    /** 1 已授权、0 未授权，< 0 为错误码。 */
    @JvmStatic external fun screenCapturePermission(request: Boolean): Int

    @JvmStatic external fun screenCaptureStop(): Int

    @JvmStatic external fun privacyScreenSupported(): Int

    /** [sizes] 每块显示器占两个（宽、高），[pixels] 为 BGRA 字节。 */
    @JvmStatic external fun privacyScreenShow(
        displays: LongArray,
        sizes: IntArray,
        pixels: Array<ByteArray>,
    ): Int

    @JvmStatic external fun privacyScreenHide(): Int

    @JvmStatic external fun sessionLockSupported(): Int

    @JvmStatic external fun sessionLock(): Int

    @JvmStatic external fun sessionUnlockSupported(): Int

    @JvmStatic external fun sessionIsLocked(): Int

    @JvmStatic external fun sessionWake(): Int

    @JvmStatic external fun sessionCheckPassword(utf8: ByteArray): Int

    @JvmStatic external fun sessionUnlock(utf8: ByteArray): Int

    /** 1 已授权、0 未授权，< 0 为错误码（不支持的平台为 GORC_ERR_NOT_SUPPORTED）。 */
    @JvmStatic external fun inputPermission(request: Boolean): Int

    @JvmStatic external fun inputPointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Int

    @JvmStatic external fun inputWheel(
        deltaX: Int,
        deltaY: Int,
    ): Int

    @JvmStatic external fun inputKey(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Int

    /** UTF-8 字节：JNI 的字符串接口是“修改版 UTF-8”，增补字符会编错。 */
    @JvmStatic external fun inputText(utf8: ByteArray): Int

    @JvmStatic external fun inputReset(): Int

    @JvmStatic external fun inputObstacle(): Int

    /** 不支持的平台为 -1。 */
    @JvmStatic external fun clipboardChangeCount(): Long

    @JvmStatic external fun keepAwakeSet(enabled: Boolean): Int

    /** 路径为 UTF-8 字节。 */
    @JvmStatic external fun clipboardSetFiles(paths: Array<ByteArray>): Int

    @JvmStatic external fun audioEnable(handle: Long): Int

    @JvmStatic external fun audioCaptureSupported(): Int

    @JvmStatic external fun audioSenderStart(
        handle: Long,
        source: Int,
    ): Int

    @JvmStatic external fun audioSenderStop(handle: Long): Int

    @JvmStatic external fun audioReceiverStart(
        handle: Long,
        output: Int,
    ): Int

    @JvmStatic external fun audioReceiverStop(handle: Long): Int

    /** out：发出、收到、丢失的包数，补的帧数，攒着的毫秒数，最大音量（千分之一）。 */
    @JvmStatic external fun audioStats(
        handle: Long,
        out: LongArray,
    ): Int
}

/**
 * 原生回调的接收者：rtc_jni.cpp 按方法名与签名查找，类和方法不得被混淆或移除。
 * 回调里的异常在这里拦下并记录，不能留在引擎线程上。
 */
internal class JniPeerCallbacks(
    private val target: EnginePeerCallbacks,
) {
    fun onLocalCandidate(
        candidate: String,
        mid: String,
    ) = guard { target.onLocalCandidate(candidate, mid) }

    fun onStateChanged(state: Int) = guard { target.onStateChanged(state) }

    fun onPathChanged(path: Int) = guard { target.onPathChanged(path) }

    fun onChannelOpen(channelId: Int) = guard { target.onChannelOpen(channelId) }

    fun onChannelClosed(channelId: Int) = guard { target.onChannelClosed(channelId) }

    fun onChannelMessage(
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    ) = guard { target.onChannelMessage(channelId, data, binary) }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            forwardEngineLog(3, "rtc", "对端连接回调抛出异常：${error::class.simpleName}: ${error.message}")
        }
    }
}

private object JniEngineRtc : EngineRtc {
    override fun createPeer(
        config: EnginePeerConfig,
        callbacks: EnginePeerCallbacks,
    ): EnginePeer {
        val handleOut = LongArray(1)
        val result =
            EngineRtcJni.peerCreate(
                role = config.role,
                iceUrls = config.iceServers.map { it.url }.toTypedArray(),
                iceUsernames = config.iceServers.map { it.username }.toTypedArray(),
                iceCredentials = config.iceServers.map { it.credential }.toTypedArray(),
                icePolicy = config.icePolicy,
                channelIds = config.channels.map { it.id }.toIntArray(),
                channelLabels = config.channels.map { it.label }.toTypedArray(),
                channelOrdered = config.channels.map { it.ordered }.toBooleanArray(),
                channelMaxRetransmits = config.channels.map { it.maxRetransmits ?: -1 }.toIntArray(),
                bindAddress = config.bindAddress,
                callbacks = JniPeerCallbacks(callbacks),
                handleOut = handleOut,
            )
        checkRtcResult(result, "创建对端连接")
        return JniEnginePeer(handleOut[0])
    }

    override fun screenCapturePermission(request: Boolean): Boolean? {
        val result = EngineRtcJni.screenCapturePermission(request)
        if (result == GORC_ERR_NOT_SUPPORTED) return null
        return checkRtcResult(result, "查询屏幕采集权限") == 1
    }

    override fun stopScreenCapture() {
        EngineRtcJni.screenCaptureStop()
    }

    override val sessionLock: EngineSessionLock? by lazy {
        if (EngineRtcJni.sessionLockSupported() != 1) return@lazy null
        EngineSessionLock { checkRtcResult(EngineRtcJni.sessionLock(), "锁定会话") }
    }

    override val privacyScreen: EnginePrivacyScreen? by lazy {
        if (EngineRtcJni.privacyScreenSupported() == 1) JniEnginePrivacyScreen else null
    }

    override val sessionUnlock: EngineSessionUnlock? by lazy {
        if (EngineRtcJni.sessionUnlockSupported() == 1) JniEngineSessionUnlock else null
    }

    override val input: EngineInput? by lazy {
        if (EngineRtcJni.inputPermission(false) == GORC_ERR_NOT_SUPPORTED) null else JniEngineInput
    }

    override fun displays(): List<EngineDisplay>? {
        val ids = LongArray(MAX_DISPLAYS)
        val ints = IntArray(MAX_DISPLAYS * DISPLAY_INTS)
        val names = arrayOfNulls<ByteArray>(MAX_DISPLAYS)
        val count = EngineRtcJni.displayList(ids, ints, names)
        if (count == GORC_ERR_NOT_SUPPORTED) return null
        if (count < 0) checkRtcResult(count, "枚举显示器")
        return (0 until minOf(count, MAX_DISPLAYS)).map { i ->
            val base = i * DISPLAY_INTS
            EngineDisplay(
                id = ids[i],
                x = ints[base],
                y = ints[base + 1],
                width = ints[base + 2],
                height = ints[base + 3],
                refreshRate = ints[base + 4],
                scalePercent = ints[base + 5],
                primary = ints[base + 6] != 0,
                name = names[i]?.decodeToString().orEmpty(),
            )
        }
    }

    override fun clockMicros(): Long = EngineRtcJni.clockNowMicros()

    override fun setKeepAwake(enabled: Boolean): Boolean = EngineRtcJni.keepAwakeSet(enabled) == 0

    override fun clipboardChangeCount(): Long? = EngineRtcJni.clipboardChangeCount().takeIf { it >= 0 }

    override fun setClipboardFiles(paths: List<String>): Boolean =
        EngineRtcJni.clipboardSetFiles(Array(paths.size) { paths[it].encodeToByteArray() }) == 0

    override fun audioCaptureSupported(): Boolean = EngineRtcJni.audioCaptureSupported() == 1

    override val cursor: EngineCursor? by lazy {
        if (EngineRtcJni.cursorState(0L, IntArray(CURSOR_INTS)) == GORC_ERR_NOT_SUPPORTED) null else JniEngineCursor
    }

    private const val DISPLAY_INTS = 7
}

private object JniEngineSessionUnlock : EngineSessionUnlock {
    override fun isLocked(): Boolean = checkRtcResult(EngineRtcJni.sessionIsLocked(), "查询锁屏") == 1

    override fun wake() {
        checkRtcResult(EngineRtcJni.sessionWake(), "点亮屏幕")
    }

    override fun checkPassword(password: ByteArray): Boolean {
        val result = EngineRtcJni.sessionCheckPassword(password)
        if (result == GORC_ERR_AUTH_FAILED) return false
        checkRtcResult(result, "验证登录密码")
        return true
    }

    override fun unlock(password: ByteArray): Boolean {
        val result = EngineRtcJni.sessionUnlock(password)
        if (result == GORC_ERR_AUTH_FAILED) return false
        checkRtcResult(result, "自动解锁")
        return true
    }
}

private object JniEnginePrivacyScreen : EnginePrivacyScreen {
    override fun show(covers: List<EnginePrivacyCover>) {
        val result =
            EngineRtcJni.privacyScreenShow(
                covers.map { it.displayId }.toLongArray(),
                covers.flatMap { listOf(it.width, it.height) }.toIntArray(),
                covers.map { it.bgra }.toTypedArray(),
            )
        checkRtcResult(result, "显示隐私屏")
    }

    override fun hide() {
        checkRtcResult(EngineRtcJni.privacyScreenHide(), "撤掉隐私屏")
    }
}

private const val CURSOR_INTS = 4

private object JniEngineCursor : EngineCursor {
    override fun state(displayId: Long): EngineCursorState? {
        val out = IntArray(CURSOR_INTS)
        val result = EngineRtcJni.cursorState(displayId, out)
        if (result == GORC_ERR_NOT_FOUND) return null
        checkRtcResult(result, "读取光标")
        return EngineCursorState(out[0] != 0, out[1], out[2], out[3].toLong() and 0xFFFF_FFFFL)
    }

    override fun shape(shapeId: Long): ByteArray? {
        val buffer = ByteArray(CURSOR_SHAPE_MAX_LENGTH)
        val length = EngineRtcJni.cursorCopyShape(shapeId.toInt(), buffer)
        if (length == GORC_ERR_NOT_FOUND) return null
        checkRtcResult(length, "复制光标形状")
        return buffer.copyOf(length)
    }
}

private object JniEngineInput : EngineInput {
    override fun permission(request: Boolean): Boolean = EngineRtcJni.inputPermission(request) == 1

    override fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Int = EngineRtcJni.inputPointer(x, y, buttons)

    override fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Int = EngineRtcJni.inputWheel(deltaX, deltaY)

    override fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Int = EngineRtcJni.inputKey(usage, pressed, modifiers)

    override fun text(text: String): Int = EngineRtcJni.inputText(text.encodeToByteArray())

    override fun reset(): Int = EngineRtcJni.inputReset()

    override fun setDisplay(displayId: Long): Int = EngineRtcJni.inputSetDisplay(displayId)

    override fun obstacle(): Int = EngineRtcJni.inputObstacle()
}

private class JniEnginePeer(
    private val handle: Long,
) : EnginePeer {
    private val guard = HandleGuard { EngineRtcJni.peerDestroy(handle) }

    override fun createOffer(): String =
        guard.use {
            val status = IntArray(1)
            val sdp = EngineRtcJni.peerCreateOffer(handle, status)
            checkRtcResult(status[0], "生成 offer")
            checkNotNull(sdp) { "引擎没有返回 offer" }
        }

    override fun createAnswer(offer: String): String =
        guard.use {
            val status = IntArray(1)
            val sdp = EngineRtcJni.peerCreateAnswer(handle, offer, status)
            checkRtcResult(status[0], "生成 answer")
            checkNotNull(sdp) { "引擎没有返回 answer" }
        }

    override fun setRemoteAnswer(answer: String) {
        guard.use { checkRtcResult(EngineRtcJni.peerSetRemoteAnswer(handle, answer), "设置 answer") }
    }

    override fun addRemoteCandidate(
        candidate: String,
        mid: String,
    ) {
        guard.use { checkRtcResult(EngineRtcJni.peerAddRemoteCandidate(handle, candidate, mid), "添加对端候选") }
    }

    override fun remoteFingerprint(): String? =
        guard.use {
            val status = IntArray(1)
            val fingerprint = EngineRtcJni.peerRemoteFingerprint(handle, status)
            if (status[0] == GORC_ERR_NOT_FOUND) return@use null
            checkRtcResult(status[0], "读取对端指纹")
            fingerprint
        }

    override fun send(
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    ): Boolean =
        guard.use {
            val result = EngineRtcJni.channelSend(handle, channelId, data, binary)
            if (result == GORC_ERR_NOT_CONNECTED) return@use false
            checkRtcResult(result, "数据通道 $channelId 发送")
            true
        }

    override fun bufferedAmount(channelId: Int): Long =
        guard.use {
            val amount = EngineRtcJni.channelBufferedAmount(handle, channelId)
            if (amount < 0) checkRtcResult(amount.toInt(), "读取发送缓冲")
            amount
        }

    override fun startVideoSender(config: EngineVideoSenderConfig) {
        guard.use {
            val result =
                EngineRtcJni.videoSenderStart(handle, config.source, config.maxLongSide, config.fps, config.bitrateKbps, config.showCursor)
            checkRtcResult(result, "开始视频发送")
        }
    }

    override fun stopVideoSender() {
        guard.use { checkRtcResult(EngineRtcJni.videoSenderStop(handle), "停止视频发送") }
    }

    override fun requestKeyframe() {
        guard.use { checkRtcResult(EngineRtcJni.videoSenderRequestKeyframe(handle), "请求关键帧") }
    }

    override fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ) {
        guard.use { checkRtcResult(EngineRtcJni.videoSenderSetTarget(handle, maxLongSide, fps, bitrateKbps), "调整视频发送") }
    }

    override fun videoSenderState(): EngineVideoSenderState? =
        guard.use {
            val out = IntArray(7)
            val result = EngineRtcJni.videoSenderState(handle, out)
            if (result == GORC_ERR_INVALID_STATE) return@use null
            checkRtcResult(result, "读取视频发送状态")
            EngineVideoSenderState(out[0], out[1], out[2], out[3], out[4], out[5], out[6])
        }

    override fun selectVideoSenderDisplay(displayId: Long) {
        guard.use { checkRtcResult(EngineRtcJni.videoSenderSelectDisplay(handle, displayId), "切换采集的显示器") }
    }

    override fun showVideoSenderCursor(show: Boolean) {
        guard.use { checkRtcResult(EngineRtcJni.videoSenderShowCursor(handle, show), "切换画面里的光标") }
    }

    override fun startVideoReceiver(renderTarget: Long) {
        guard.use { checkRtcResult(EngineRtcJni.videoReceiverStart(handle, renderTarget), "开始视频接收") }
    }

    override fun stopVideoReceiver() {
        guard.use { checkRtcResult(EngineRtcJni.videoReceiverStop(handle), "停止视频接收") }
    }

    override fun enableAudio() {
        guard.use { checkRtcResult(EngineRtcJni.audioEnable(handle), "启用声音") }
    }

    override fun startAudioSender(tone: Boolean) {
        guard.use { checkRtcResult(EngineRtcJni.audioSenderStart(handle, if (tone) 1 else 0), "开始发送声音") }
    }

    override fun stopAudioSender() {
        guard.use { checkRtcResult(EngineRtcJni.audioSenderStop(handle), "停止发送声音") }
    }

    override fun startAudioReceiver(discard: Boolean) {
        guard.use { checkRtcResult(EngineRtcJni.audioReceiverStart(handle, if (discard) 1 else 0), "开始播放声音") }
    }

    override fun stopAudioReceiver() {
        guard.use { checkRtcResult(EngineRtcJni.audioReceiverStop(handle), "停止播放声音") }
    }

    override fun audioStats(): EngineAudioStats =
        guard.use {
            val out = LongArray(6)
            checkRtcResult(EngineRtcJni.audioStats(handle, out), "读取声音统计")
            EngineAudioStats(out[0], out[1], out[2], out[3], out[4].toInt(), out[5].toInt())
        }

    override fun videoStats(): EngineVideoStats =
        guard.use {
            val out = LongArray(7)
            checkRtcResult(EngineRtcJni.videoStats(handle, out), "读取视频统计")
            EngineVideoStats(out[0], out[1], out[2], out[3], out[4], out[5].toInt(), out[6].toInt())
        }

    override fun videoLatency(): EngineVideoLatency =
        guard.use {
            val out = LongArray(3)
            checkRtcResult(EngineRtcJni.videoLatency(handle, out), "读取延迟统计")
            EngineVideoLatency(out[0].toInt(), out[1], out[2])
        }

    override fun videoDetails(): EngineVideoDetails =
        guard.use {
            val out = LongArray(4)
            val names = arrayOfNulls<ByteArray>(2)
            checkRtcResult(EngineRtcJni.videoDetails(handle, out, names), "读取编解码细节")
            EngineVideoDetails(
                encoderKind = out[0].toInt(),
                encoderName = names[0]?.decodeToString().orEmpty(),
                encoderMicros = out[1].toInt(),
                decoderKind = out[2].toInt(),
                decoderName = names[1]?.decodeToString().orEmpty(),
                bytesReceived = out[3],
            )
        }

    override fun networkState(): EngineNetworkState? =
        guard.use {
            val out = IntArray(3)
            val result = EngineRtcJni.networkState(handle, out)
            if (result == GORC_ERR_NOT_FOUND || result == GORC_ERR_INVALID_STATE) return@use null
            checkRtcResult(result, "读取网络状况")
            EngineNetworkState(out[0], out[1], out[2])
        }

    override fun destroy() = guard.close()
}

internal actual fun platformEngineRtc(): EngineRtc? = JniEngineRtc
