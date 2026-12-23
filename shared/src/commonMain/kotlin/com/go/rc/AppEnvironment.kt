package com.go.rc

import com.go.rc.controlled.ControlledHost
import com.go.rc.controlled.ControlledIndicator
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.signal.LanNetwork
import com.go.rc.core.storage.AppDirectories

/**
 * 宿主传给共享界面的运行环境。平台与目录只能由宿主取得（Android 的 Context、鸿蒙的应用上下文、iOS 的沙箱），
 * 共享代码不自行推断。
 */
data class AppEnvironment(
    /** 本机平台；决定能力矩阵（docs/01 §4），例如本机能否被控。 */
    val platform: DevicePlatform,
    /** 应用私有目录；浏览器没有文件系统，为 null，数据改存 IndexedDB。 */
    val directories: AppDirectories?,
    /**
     * 本机多开时的配置名（桌面 `gorc.profile`，docs/02 §8）：安全存储条目加此前缀，使每个实例有独立的设备身份。
     * 宿主同时要给出独立的 [directories]。null 为默认配置，条目名不变。
     */
    val profile: String? = null,
    /**
     * 只在该地址上收集 ICE 主机候选，仅供诊断（桌面 `gorc.rtc.bindAddress`，docs/02 §8）：本机多开联调时绑 127.0.0.1，
     * 避开 TUN 代理等虚拟网卡让主机候选互不相通。正式使用为 null。
     */
    val rtcBindAddress: String? = null,
    /**
     * 本机屏幕刷新率（Hz），主控端经 `caps` 告诉被控端，用来限制帧率（docs/01 §6.2：实际帧率不超过主控端刷新率）。
     * 宿主取不到时为 null，此时不按主控端屏幕限制。
     */
    val displayRefreshRate: Int? = null,
    /**
     * 本机名称（桌面为系统的计算机名）：显示在对方的确认窗口、局域网设备列表里。宿主取不到时为 null，改用平台名。
     */
    val deviceName: String? = null,
    /** 系统剪贴板（文本），会话授予 clipboard 权限时双向同步（docs/03 §9.4）。宿主还没有实现时为 null，此时不同步。 */
    val clipboard: ClipboardAccess? = null,
    /**
     * 局域网发现（ADR-024）：需要平台上下文才能创建的实现由宿主提供（Android 的 NsdManager）；为 null 时用
     * core:signal 的 platformLanNetwork()（桌面为 JmDNS）。
     */
    val lanNetwork: LanNetwork? = null,
    /** 宿主提供的被控能力（Android）；为 null 时用原生引擎的实现（桌面），或本机不能被控。 */
    val controlledHost: ControlledHost? = null,
    /** 应用窗口之外的被控提示：Android 就是 [controlledHost]，桌面单独提供；不能被控的平台为 null。 */
    val controlledIndicator: ControlledIndicator? = controlledHost,
    /**
     * 开发联调：启动后按这段连接信息（与首页“粘贴”的格式相同）自动发起连接，省得在模拟器里手动输入。
     * 只由开发时的启动参数提供（iOS 为启动环境变量 GORC_DEBUG_CONNECT，普通用户无法设置），正式使用为 null。
     * 只省去主控端的输入，被控端照常要确认。
     */
    val debugConnect: String? = null,
    /**
     * 不是从安装好的应用启动（桌面用 `./gradlew :desktopApp:run` 开发调试）。macOS 按“负责的进程”检查屏幕录制与辅助功能
     * 权限，这时记在启动它的终端或 IDE 名下，而不是 GoRC：设置里给 GoRC 开了也不生效。被控提示条据此多说明一句。
     */
    val developmentLaunch: Boolean = false,
    /**
     * 网页经 https 打开（只有 Web 会为 true）：浏览器按混合内容规则拦截 `ws://` 的局域网地址，只能经 `wss://` 信令服务器
     * 连接（docs/02 §3.6）。首页据此给出不同的连接提示。
     */
    val securePage: Boolean = false,
    /**
     * 网页是否处在浏览器的安全上下文（https 或本机 localhost）；其他平台恒为 true。经 `http://<局域网 IP>` 打开时为 false：
     * 浏览器不提供 WebCrypto，设备身份无法加密保存；明文网页本身也可能被同网段的人篡改、偷走临时密码，所以不允许发起连接，
     * 而不是换一种存法绕过去（docs/02 §3.6）。
     */
    val secureContext: Boolean = true,
)
