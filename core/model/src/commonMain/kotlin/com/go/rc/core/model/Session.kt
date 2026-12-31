package com.go.rc.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 会话中可单独授予的权限（docs/03-protocol-and-security.md §8）。 */
@Serializable
enum class SessionPermission {
    /** 查看被控端画面；任何会话都必须包含。 */
    @SerialName("view")
    VIEW_SCREEN,

    /** 用键盘、鼠标或触控操作被控端。 */
    @SerialName("control")
    CONTROL_INPUT,

    /** 双向同步剪贴板文本与图片。 */
    @SerialName("clipboard")
    CLIPBOARD,

    /** 双向传输文件。 */
    @SerialName("file")
    FILE_TRANSFER,

    /** 听到被控端正在播放的声音，不包括麦克风。 */
    @SerialName("audio")
    AUDIO,

    /** 锁屏、注销、重启和 Ctrl+Alt+Del 等系统操作。 */
    @SerialName("system")
    SYSTEM_ACTIONS,
    ;

    companion object {
        /** 默认请求的权限：查看、操控、剪贴板、文件（ADR-041）、声音（ADR-045）。被控端的确认窗口里全都勾上，用户可以取消。 */
        val ATTENDED_DEFAULT: Set<SessionPermission> = setOf(VIEW_SCREEN, CONTROL_INPUT, CLIPBOARD, FILE_TRANSFER, AUDIO)

        /** 只传文件（ADR-042）：没有画面，也不能操作。 */
        val FILES_ONLY: Set<SessionPermission> = setOf(FILE_TRANSFER)
    }
}

/** 媒体与数据实际走的链路，界面和统计据此提示用户（docs/02-architecture.md §5）。 */
@Serializable
enum class ConnectionPath {
    /** 同一局域网内的直连，候选地址均为本机地址。 */
    @SerialName("lan")
    LAN_DIRECT,

    /** 经 STUN 打洞成功的公网点对点连接。 */
    @SerialName("p2p")
    P2P,

    /** 经 TURN 中继服务器转发；中继只能看到密文。 */
    @SerialName("relay")
    RELAY,
}

/** 只传文件的会话：对方看不到屏幕，本机不采集、不弹共享窗口（docs/03 §8）。 */
val Set<SessionPermission>.filesOnly: Boolean
    get() = SessionPermission.FILE_TRANSFER in this && SessionPermission.VIEW_SCREEN !in this
