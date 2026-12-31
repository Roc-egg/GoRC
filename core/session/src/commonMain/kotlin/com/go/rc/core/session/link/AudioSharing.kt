package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.rtc.AudioSourceKind
import com.go.rc.core.rtc.AudioStartResult
import com.go.rc.core.rtc.RtcPeer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * 被控端：按主控端的要求开始、停止采集声音（ADR-045）。打开声音设备可能要几百毫秒，在自己的协程里做，不耽误会话。
 * 没有权限、没有声音设备时隔几秒再试：用户允许了、插上耳机了就自动开始，对方不用重连。
 */
internal class AudioSharing(
    private val source: AudioSourceKind,
    private val background: CoroutineDispatcher = Dispatchers.Default,
) {
    private val log = Logger("audio")

    private class Wanted(
        val peer: RtcPeer,
        val on: Boolean,
    )

    private val wanted = MutableStateFlow<Wanted?>(null)
    private val mutableState = MutableStateFlow<AudioStateKind?>(null)

    /** 主控端问过以后才有。 */
    val state: StateFlow<AudioStateKind?> = mutableState.asStateFlow()

    /** 主控端要或不要声音；换了连接要再叫一次，旧连接上的随它一起关掉。 */
    fun set(
        peer: RtcPeer,
        on: Boolean,
    ) {
        wanted.value = Wanted(peer, on)
    }

    suspend fun run() {
        wanted.collectLatest { target ->
            if (target == null) return@collectLatest
            if (!target.on) {
                withContext(background) { target.peer.stopAudioSender() }
                show(AudioStateKind.OFF)
                return@collectLatest
            }
            while (true) {
                val result = withContext(background) { target.peer.startAudioSender(source) }
                show(result.toState())
                if (result == AudioStartResult.STARTED || result == AudioStartResult.NOT_SUPPORTED) break
                delay(RETRY_MILLIS)
            }
        }
    }

    private fun show(state: AudioStateKind) {
        if (mutableState.value != state) log.i { "声音采集：$state" }
        mutableState.value = state
    }

    private fun AudioStartResult.toState(): AudioStateKind =
        when (this) {
            AudioStartResult.STARTED -> AudioStateKind.PLAYING
            AudioStartResult.PERMISSION_DENIED -> AudioStateKind.PERMISSION_REQUIRED
            AudioStartResult.NOT_SUPPORTED -> AudioStateKind.UNSUPPORTED
            AudioStartResult.FAILED -> AudioStateKind.FAILED
        }

    private companion object {
        const val RETRY_MILLIS = 3_000L
    }
}
