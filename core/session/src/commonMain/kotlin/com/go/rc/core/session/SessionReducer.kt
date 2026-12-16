package com.go.rc.core.session

/**
 * 会话状态转移的纯函数；不合当前状态的事件被忽略（返回原状态），由调用方记录日志。
 *
 * 状态机不做 I/O，所以能在 commonTest 里穷举验证；协程里的会话编排器只负责把网络与用户事件翻译成 [SessionEvent]。
 */
object SessionReducer {
    /** 传输中断后最多尝试的 ICE 重启次数。 */
    const val MAX_RECONNECT_ATTEMPTS = 5

    fun reduce(
        state: SessionState,
        event: SessionEvent,
    ): SessionState {
        if (state is SessionState.Closed) return state
        terminalFor(state, event)?.let { return it }
        return when (state) {
            SessionState.Idle -> {
                if (event is SessionEvent.Start) SessionState.Resolving(event.target) else state
            }

            is SessionState.Resolving -> {
                if (event is SessionEvent.PeerResolved) SessionState.Authenticating(state.target) else state
            }

            is SessionState.Authenticating -> {
                if (event is SessionEvent.AuthSucceeded) SessionState.AwaitingApproval(state.target) else state
            }

            is SessionState.AwaitingApproval -> {
                if (event is SessionEvent.Approved) SessionState.Negotiating(state.target, event.granted) else state
            }

            is SessionState.Negotiating -> {
                if (event is SessionEvent.TransportConnected) SessionState.Connected(state.target, state.granted, event.path) else state
            }

            is SessionState.Connected -> {
                when (event) {
                    // 已连接时再次收到连通事件表示 ICE 切换了候选对，例如从中继升级为 P2P。
                    is SessionEvent.TransportConnected -> state.copy(path = event.path)

                    SessionEvent.TransportLost -> SessionState.Reconnecting(state.target, state.granted, attempt = 1)

                    else -> state
                }
            }

            is SessionState.Reconnecting -> {
                when (event) {
                    is SessionEvent.TransportConnected -> {
                        SessionState.Connected(state.target, state.granted, event.path)
                    }

                    SessionEvent.TransportLost -> {
                        if (state.attempt >= MAX_RECONNECT_ATTEMPTS) {
                            SessionState.Closed(CloseReason.NETWORK_FAILED)
                        } else {
                            state.copy(attempt = state.attempt + 1)
                        }
                    }

                    else -> {
                        state
                    }
                }
            }

            is SessionState.Closed -> {
                state
            }
        }
    }

    /** 任何非终态都适用的结束事件；建链超时只在尚未连上时生效。 */
    private fun terminalFor(
        state: SessionState,
        event: SessionEvent,
    ): SessionState? {
        if (state == SessionState.Idle) return null
        return when (event) {
            SessionEvent.LocalHangup -> {
                SessionState.Closed(CloseReason.LOCAL_HANGUP)
            }

            SessionEvent.RemoteHangup -> {
                SessionState.Closed(CloseReason.REMOTE_HANGUP)
            }

            is SessionEvent.Rejected -> {
                SessionState.Closed(CloseReason.REJECTED, event.reason)
            }

            is SessionEvent.Failed -> {
                SessionState.Closed(event.reason)
            }

            SessionEvent.SetupTimeout -> {
                if (state is SessionState.Connected ||
                    state is SessionState.Reconnecting
                ) {
                    null
                } else {
                    SessionState.Closed(CloseReason.TIMEOUT)
                }
            }

            else -> {
                null
            }
        }
    }
}
