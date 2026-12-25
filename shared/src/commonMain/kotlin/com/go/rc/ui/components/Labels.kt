package com.go.rc.ui.components

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.path_lan
import gorc.shared.generated.resources.path_p2p
import gorc.shared.generated.resources.path_relay
import gorc.shared.generated.resources.permission_audio
import gorc.shared.generated.resources.permission_clipboard
import gorc.shared.generated.resources.permission_control
import gorc.shared.generated.resources.permission_file
import gorc.shared.generated.resources.permission_system
import gorc.shared.generated.resources.permission_view
import gorc.shared.generated.resources.platform_android
import gorc.shared.generated.resources.platform_harmonyos
import gorc.shared.generated.resources.platform_ios
import gorc.shared.generated.resources.platform_linux
import gorc.shared.generated.resources.platform_macos
import gorc.shared.generated.resources.platform_web
import gorc.shared.generated.resources.platform_windows
import org.jetbrains.compose.resources.StringResource

/** 权限的界面文案（docs/03 §8）。 */
val SessionPermission.label: StringResource
    get() =
        when (this) {
            SessionPermission.VIEW_SCREEN -> Res.string.permission_view
            SessionPermission.CONTROL_INPUT -> Res.string.permission_control
            SessionPermission.CLIPBOARD -> Res.string.permission_clipboard
            SessionPermission.FILE_TRANSFER -> Res.string.permission_file
            SessionPermission.AUDIO -> Res.string.permission_audio
            SessionPermission.SYSTEM_ACTIONS -> Res.string.permission_system
        }

/** 平台名称的界面文案。 */
val DevicePlatform.label: StringResource
    get() =
        when (this) {
            DevicePlatform.ANDROID -> Res.string.platform_android
            DevicePlatform.IOS -> Res.string.platform_ios
            DevicePlatform.HARMONY_OS -> Res.string.platform_harmonyos
            DevicePlatform.WINDOWS -> Res.string.platform_windows
            DevicePlatform.MACOS -> Res.string.platform_macos
            DevicePlatform.WEB -> Res.string.platform_web
            DevicePlatform.LINUX -> Res.string.platform_linux
        }

/** 链路类型的界面文案（docs/02 §5.1）。 */
val ConnectionPath.label: StringResource
    get() =
        when (this) {
            ConnectionPath.LAN_DIRECT -> Res.string.path_lan
            ConnectionPath.P2P -> Res.string.path_p2p
            ConnectionPath.RELAY -> Res.string.path_relay
        }
