package com.go.rc

import com.go.rc.controlled.ControlledHost
import com.go.rc.controlled.ControlledIndicator
import com.go.rc.controlled.PrivacyHost
import com.go.rc.controlled.ScreenShareHost
import com.go.rc.controlled.SharingProcess
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.signal.LanNetwork
import com.go.rc.core.storage.AppDirectories
import com.go.rc.core.storage.DocumentStore
import com.go.rc.update.UpdateInstaller
import com.go.rc.update.WebUpdate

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
    /** 浏览与收发文件（ADR-041）；浏览器没有文件系统，为 null，不提供文件传输，被控时也不给这项权限。 */
    val files: FilesHost? = null,
    /**
     * 局域网发现（ADR-024）：需要平台上下文才能创建的实现由宿主提供（Android 的 NsdManager）；为 null 时用
     * core:signal 的 platformLanNetwork()（桌面为 JmDNS）。
     */
    val lanNetwork: LanNetwork? = null,
    /** 宿主提供的被控能力（Android）；为 null 时用原生引擎的实现（桌面），或本机不能被控。 */
    val controlledHost: ControlledHost? = null,
    /** 每次会话都要系统授权共享屏幕的平台：Android 就是 [controlledHost]，鸿蒙与 iOS 27 起单独提供；其他平台为 null。 */
    val screenShareHost: ScreenShareHost? = controlledHost,
    /** 文档存储；为 null 时按 [directories] 创建。iOS 的主应用与广播扩展要共用一部分文档，由宿主提供（ADR-031）。 */
    val documents: DocumentStore? = null,
    /** 被控会话可能由另一个进程接手（iOS 的广播扩展，ADR-032）；其他平台、以及装法不支持扩展时为 null。 */
    val sharingProcess: SharingProcess? = null,
    /** 应用窗口之外的被控提示：Android、鸿蒙、iOS 就是 [screenShareHost]，桌面单独提供；不能被控的平台为 null。 */
    val controlledIndicator: ControlledIndicator? = screenShareHost,
    /** 隐私屏的图片与绘制（桌面，ADR-034）；其他平台为 null，设置里不显示。 */
    val privacyHost: PrivacyHost? = null,
    /** 登录系统后自动启动（安装好的桌面应用）；其他情况为 null，设置里不显示。 */
    val autostart: Autostart? = null,
    /** 不让电脑自己睡眠（桌面，ADR-046）；其他平台为 null，设置里不显示。 */
    val keepAwake: KeepAwake? = null,
    /** 关闭窗口后留在后台（桌面，ADR-038）；其他平台、以及收起后没法再打开的桌面为 null。 */
    val background: BackgroundHost? = null,
    /** 会话页的全屏（桌面、Android）；其他平台还没有做，为 null，不显示按钮。 */
    val fullscreen: FullscreenHost? = null,
    /** 主窗口之外的控制窗口与文件窗口（桌面，ADR-042）；手机与网页为 null，会话占满整个界面。 */
    val windows: AppWindows? = null,
    /** 把统计悬浮在画面上（桌面、Web，那里的画面盖在界面之上）；触屏平台直接叠放，为 null。 */
    val pictureOverlay: PictureOverlay? = null,
    /** 能在应用里下载并安装更新的平台（桌面安装版、Android 发布版，ADR-037）；其他情况为 null，只提示去下载。 */
    val updateInstaller: UpdateInstaller? = null,
    /** 网页版怎么更新：取网站上部署的版本与刷新页面；其他平台为 null，从 GitHub 检查。 */
    val webUpdate: WebUpdate? = null,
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
    /**
     * 左上角被系统窗口按钮（关闭、最小化、全屏）占用的宽度，单位 dp。macOS 桌面的界面铺到标题栏下面，顶部一条要让开它们；
     * 其他平台为 0。
     */
    val windowControlsWidth: Int = 0,
    /**
     * 界面用深色还是浅色变化时调用（设置里可以不跟随系统，docs/01 §8.5；触屏的会话页总是深色）。宿主据此换状态栏图标、
     * 标题栏的颜色，否则浅色图标会叠在浅色界面上看不见。followsSystem 为 true 时现在就是系统的样子，宿主应撤掉自己的
     * 指定，否则之后系统切换深浅色时界面收不到（iOS 由同一个设置决定两者）。
     */
    val onAppearanceChange: ((dark: Boolean, followsSystem: Boolean) -> Unit)? = null,
)
