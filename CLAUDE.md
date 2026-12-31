# CLAUDE.md

Go远程（GoRC，包名 `com.go.rc`）：开源、端到端加密的跨平台远程控制（Android / iOS / HarmonyOS / Windows / macOS / Linux / Web）。

## 开工前必读

- 先读与任务相关的文档章节：产品 `docs/01`、架构 `docs/02`、协议与安全 `docs/03`、媒体与延迟 `docs/04`、规范 `docs/05`、计划 `docs/06`、ADR `docs/07`。
- 当前批次与范围以 `docs/06-delivery-plan.md` 为准；不做批次范围外的功能。
- 改变产品行为、协议、架构时，先改文档或新增 ADR，再改代码，同一次提交。

## 硬性规则

- 视频帧不进入 Kotlin；数据面在 `native/`（C++），Kotlin 只做控制面（ADR-003）。
- 密码学原语只经 `CryptoProvider` 调用，Kotlin 中不实现任何密码算法（ADR-017）。
- 协议兼容：只能追加字段/类型；`@SerialName` 与二进制布局发布后不可修改（docs/03 §2、§9.3）。
- 引擎 C API（`engine.h`）只追加；破坏性变更必须同时递增 `GORC_ENGINE_API_VERSION` 与 Kotlin 的 `EXPECTED_ENGINE_API_VERSION`。JNI 方法改动同步 `engine_jni.cpp`、`EngineJni` 与 `androidApp/proguard-rules.pro`。
- 模块依赖遵守 docs/02 §2 的依赖规则表。
- 日志不得包含密码、密钥、SDP 全文、完整 IP、剪贴板、按键内容（docs/05 §6）。
- 界面文案放 `shared/src/commonMain/composeResources/values/strings.xml`（中文，默认）与 `values-en/strings.xml`（英文），两份同时改（ADR-019）。
- 不得新增绕过端到端加密、被控端确认、被控浮条的开关。唯一的例外是电脑的主人自己设的固定密码：用它连接不再确认（ADR-046）。
- 新增 Kotlin 依赖前确认 CPF-KMP-CMP 是否有 ohosArm64 构件，并同步 `gradle/ohos-versions.properties`（docs/05 §11）。
- 签名材料不提交；`harmonyApp/build-profile.json5` 的 `signingConfigs` 必须保持为空。
- 注释、KDoc、文档、提交信息用中文，写“为什么”。

## 常用命令

```bash
git submodule update --init --recursive                   # 原生依赖 libdatachannel、OpenSSL、Opus
tools/native/build.sh host iossim-arm64                   # 原生引擎（本机 macOS + iOS 模拟器，host 会跑 ctest），产物在 native/out/
tools/native/build.sh android-arm64-v8a android-x86_64 ios-arm64 ohos-arm64-v8a   # 其余平台；Windows 用 build-windows.ps1；Linux 在对应架构的 Ubuntu 上 build.sh host（先 tools/linux/install-build-deps.sh，会在虚拟屏幕里真实采集与操作）
./gradlew spotlessApply                                   # 格式化（ktlint）
./gradlew checkVersionConsistency jvmTest :server:test    # 版本一致性与单元测试（本机有引擎时含引擎 JVM 测试）
./gradlew iosSimulatorArm64Test                           # iOS 模拟器测试（需要 iossim-arm64 引擎）
./gradlew :core:crypto:wasmJsNodeTest                     # Web 端密码学（@noble）在 Node.js 中的已知答案测试（与原生引擎同一组向量）
./gradlew :webApp:wasmJsBrowserDistribution               # Web 产物在 webApp/build/dist/wasmJs/productionExecutable（本机用 http://localhost 打开才能连局域网地址）
python3 tools/fonts/subset-noto-sans-sc.py <NotoSansSC[wght].ttf> shared/src/wasmJsMain/composeResources/font/noto_sans_sc_regular.ttf   # 界面文案改动后重新生成 Web 字体（需要 fonttools）
python3 design/branding/export-icons.py                    # 重新导出各平台图标（需要 Pillow，参数只写在脚本里）
./gradlew :server:run                                     # 本机信令服务端（ws://127.0.0.1:21880）；测试包可用 -Pgorc.defaultSignalServer=ws://… 内置地址
./gradlew :desktopApp:run -Pgorc.profile=b -Pgorc.rtc.bindAddress=127.0.0.1   # 本机多开联调主控/被控：独立目录与设备身份，候选只绑回环
./gradlew :server:loadTest                                # 信令服务端压测（先启动服务端，见 deploy/README.md）
./gradlew :androidApp:assembleDebug :webApp:compileKotlinWasmJs :desktopApp:compileKotlin :shared:compileKotlinIosSimulatorArm64
ANDROID_SERIAL=<模拟器> ./gradlew :androidApp:connectedDebugAndroidTest   # 设备上的引擎与 Keystore 测试
GORC_PUBLIC_SERVERS=1 ./gradlew :core:signal:jvmTest --tests '*PublicServersLiveTest*' :core:session:jvmTest --tests '*PublicConnectLiveTest*'   # 用真实的第三方公共服务器走一遍找人、握手、出画面（ADR-040）；增减 PublicServers 清单与发布前跑
GORC_MANUAL_CONTROLLED_SECONDS=600 ./gradlew :core:session:jvmTest --tests '*ManualControlledPeer*'   # 手动联调被控端：21901 端口、密码 test2345（固定密码 manual-fixed-42）、自动接受并信任对方、合成画面、mDNS 发布、每 20 秒换一次的假剪贴板（模拟器连 10.0.2.2:21901；加 GORC_MANUAL_SIGNAL=ws://127.0.0.1:21880 同时连本机信令服务器，日志给出设备码；GORC_MANUAL_CAPTURE_DENIED=1 假装没有录屏权限；GORC_MANUAL_FILES=<文件夹> 允许传文件，只给对方看这个文件夹）
./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp   # 鸿蒙共享库（需要 ohos-arm64-v8a 引擎）
git tag v<app-versionName> && git push origin v<app-versionName>   # 发布：Actions 构建各平台安装包并创建 Release（先写 docs/releases/v<版本>.md，docs/05 §9）
tools/ios/package-unsigned-ipa.sh                         # iOS 未签名 IPA（ADR-022）
SIMCTL_CHILD_GORC_DEBUG_CONNECT="局域网地址：127.0.0.1:21901 临时密码：test2345" xcrun simctl launch booted com.go.rc   # iOS 模拟器自动连手动联调被控端
tools/harmony/package-unsigned-hap.sh [debug|release]     # 鸿蒙未签名 HAP
tools/linux/package-deb.sh                                # Ubuntu 安装包（在 22.04 上、先编译引擎；ADR-036）
tools/macos/package-dmg.sh                                # macOS 安装包，用 ~/.gorc-release/ 里固定的证书签名（先编译引擎；ADR-039）
tools/server/package-server.sh                            # 服务端安装包（服务器上用 deploy/gorc-server.sh 安装与更新，见 deploy/README.md）
```

iOS 与鸿蒙的 Kotlin 编译需要对应平台的引擎产物（cinterop 嵌入或链接），缺少时 Gradle 会提示要运行的脚本。

## 代码地图

- `build-logic/`：约定插件 `gorc.kmp.library`（目标平台、鸿蒙反射声明 ohosArm64）、`gorc.kmp.compose`；`useNativeEngineInJvmTests()`
- `core/log`：`Log`、`Logger`、`ConsoleLogSink`、`Redact`、`LogRecord.formatLine`
- `core/engine`：`Engines.load()`、`NativeEngine`（版本、回环自检、安全存储、`crypto` 握手原语）；Android 屏幕采集桥 `AndroidScreenCapture`（由 `screen_capture_jni.cpp` 回调，宿主实现 `AndroidScreenHost`）；`jvmAndAndroidMain/EngineJni`（JNI）、`nativeMain`（cinterop，`.def` 由构建按目标生成）
- `core/storage`：`AppDirectories`、`DocumentStore`、`VersionedStore`、`SecretStore`（Android Keystore / iOS Keychain / Web WebCrypto；桌面与鸿蒙在 `engineSecretsMain` 经引擎）、`RollingFileLogSink`
- `core/model`：`DeviceId`（Luhn）、`QualityMode`、`CodecNegotiation`、`DevicePlatform.capabilities`、`SessionPermission`
- `core/protocol`：`SignalMessage`、`PeerMessage`/`SealedBody`、`ControlMessage`、`DataChannelSpec`、`realtime/RealtimeCodec`、`chunked/AuxCodec`（`gorc-aux` 分块；目录不能叫 aux，Windows 保留名）、`file/`（`gorc-file` 的消息与数据块、清洗对方文件名的 `SafePath`）
- `core/crypto`：`CryptoProvider`（原生经 `platformCryptoProvider()` 调引擎；Web 为 `NobleCryptoProvider`，全部用 @noble，`Noble*.kt` 是各 npm 模块的外部声明）、`IdentityKeyStore`、`AccessPassword`、`LockoutPolicy`/`LockoutTracker`、`SafetyNumber`、`Spake2Plus`（RFC 9383）、`TrustKeyExchange`（信任设备的免密密钥交换，docs/03 §6.4）、`SealedChannel`、`IdentityProof`
- `core/rtc`：`RtcEngine` 等 WebRTC 抽象（含 `displays()` 与推流中切换显示器）、被控端 `InputInjector` 与 `CursorReader`；`platformRtcEngine()`（engineBackedMain，经 core:engine 的 `EngineRtc` 绑定；wasmJsMain 的 `BrowserRtcPeer` 用浏览器 RTCPeerConnection，只做主控端，`attachVideo` 把画面交给 `<video>`）
- `core/media`：`QualityPolicy`（与 docs/04 §3 的参数和示例表由测试锁定）、`QualityController`（随带宽估计调整画质的防抖，docs/04 §3.5）、`AssumedNetwork`（还没有带宽估计时按链路假定的网络，docs/04 §3.6）
- `core/session`：`SessionState`、`SessionReducer`；`handshake/`（`PeerAddress`：服务器 relay 的设备码或局域网连接；`PeerHub` 按地址与 sessionId 分发对端消息、`LanPeerTransport` 与 `MultiPeerTransport`、`ControllerHandshake`、`ControlledEndpoint`、`SecureSession` 收发 Sealed 消息；信任设备的授权 `TrustGrant` 与存储接口 `TrustedControllers`，ADR-027）；`link/PeerLink`（加密会话上交换 SDP/候选、核对 DTLS 指纹、被控端推流、按主控端的画质档位调整推流、多显示器列表与切换；断线时在同一会话里按 generation 重建连接，ADR-025；走中继时并行试直连、通了换过去，ADR-033，节奏在 `link/DirectRetry`）、`link/CursorSync`（光标分离：被控端 `CursorSender`、主控端 `RemoteCursor` 与形状缓存）、`link/AuxLink`（`gorc-aux` 收发，剪贴板与光标形状共用）、`link/SessionControl`（`gorc-control` 通道的 JSON 收发、编码目标计算、时钟对齐 `ClockSync` 与 `LinkLatency`）、`link/ClipboardSync`（剪贴板的文字与图片同步 ADR-043，`ClipboardAccess` 由宿主提供）、`link/ClipboardFiles`（电脑之间复制粘贴文件 ADR-044：主控端拦下粘贴的按键、先传再替用户按，对方复制的点一下才取）、`link/AudioSharing`（被控端按主控端的要求采集声音 ADR-045）、`link/FileTransfers`（浏览与收发文件 ADR-041：只由主控端发起，`gorc-file` 通道、排队与暂停、断点续传，一批的收发细节在 `FileBatches`，在途的量由 `FileWindow` 按排队延迟控制；读写由宿主的 `FileStore` 提供，见 shared 的 `FilesHost`）、`link/RemoteInput`（主控端 `InputSender` 发键鼠，被控端 `InputReceiver` 检查授权后注入）
- `core/signal`：跨网络牵线的共同接口 `Rendezvous`，由 `SwitchingRendezvous` 在两种途径间切换：自建信令 `SignalClient`（认证、心跳、重连、lookup、relay），第三方公共服务器 `PublicSignalClient`（ADR-040：清单 `PublicServers`、MQTT 报文 `Mqtt.kt`、设备码与信箱的推算和加密 `PublicAddressing`，消息在 `core/protocol` 的 `PublicMessage`）；`SignalState`、`SignalUrl`（ws/wss 地址规则）、`SignalTransport` / `ktorSignalTransport()`；局域网直连（ADR-024）：`LanNetwork`（`LanAddress`、`LanTxt`、`LanDevice`），`LanSignalServer`（在 lanServerMain，能被控的平台共用：Ktor CIO 监听 `/v1/lan`、来源与频率限制），jvm 实现 `JvmLanNetwork`（JmDNS 发布，`MdnsBrowser` 自己定期查询，ADR-029），Android 的 `AndroidLanNetwork`（NsdManager 发布与浏览，由宿主经 `AppEnvironment.lanNetwork` 提供），iOS 的 `IosLanNetwork`（NSNetService；能共享屏幕的进程监听，`listeningLanNetwork()`），主应用与扩展之间的 `LocalLink`，鸿蒙的在 shared 的 ohosMain（`OhosLanNetwork`），Web 的 `platformLanNetwork()` 为 null
- `core/crypto` 的设备身份：`platformIdentityKeyStore(secrets)`（原生经引擎 Ed25519，Web 经 @noble/curves）
- `shared`：`App(environment)`、`AppEnvironment`、`AppServices`（日志、引擎、存储、身份、信令、握手装配）、`RemoteAccess`（临时密码、确认窗口桥接）、`TrustedAccess`（信任设备：被控端读写授权，主控端认出信任的设备与要试的地址）、`jvmMain/AwtClipboard`（桌面剪贴板的文字、图片与文件）、`jvmMain/ui/controlled/ControlledFloatingBar`（桌面被控时的置顶浮条，经 `ControlledIndicator` 与共享代码衔接）、同目录的 `PortalScreenShareHost`（Linux 的 Wayland 会话：系统弹窗授权与系统里停止共享）、`ConnectionStatus`、`OwnRelay`（用户自己的 TURN）、`StunSelector`（从勾选的公共 STUN 里挑最快的）、`data/*`（设置、最近连接、信任的设备 `TrustedDevicesRepository`、`AssignedDeviceIdRepository`、`ConnectionShareText` 复制与粘贴连接信息）、`ui/*` 页面（`ui/theme`：配色、“晨曦”渐变 `heroGradient` 与数字字体；`ui/shell/AppShell`：顶部 / 底部导航；`ui/components`：按钮、输入框、连线 `LinkLine` 等共用控件；`ui/home`：两张卡片与输入区；`ui/devices/DeviceEntry`：三个来源合并成一张设备列表；桌面 `jvmMain/ui/remote`：JAWT 画面与键鼠转发 `RemoteInputForwarder`、`AwtKeyUsage`；触屏主控 `ui/remote/TouchRemoteView`（视口、触控板/直接触控手势、光标叠加）与 `TouchControls`（软键盘、特殊按键）；`androidMain` 的 SurfaceView 画面与 `AndroidClipboard`）；`iosMain/MainViewController`（`IosClipboard`、画面 `RemoteVideoView`；iOS 27 起在应用里共享屏幕 `IosScreenShareHost`（采集在 iosApp 的 `ScreenCapturer.swift`），更早的系统由广播扩展接手：扩展的主体 `BroadcastController`、主应用一侧 `IosSharingProcess`、两者共用的 `IosSharedData`，ADR-032）、`wasmJsMain`（Web：`WebApp` 先加载自带的中文字体再显示界面；`<video>` 经 `HtmlElementView` 嵌入、键鼠监听与 `BrowserKeyUsage`、CSS 远端光标、只写的 `BrowserClipboard`）、`ohosMain/MainArkUIViewController`（画面经 ArkUIView 放置 harmonyApp 的 ArkTS 构建器 `gorc_remote_video`，见 `harmonyApp/entry/src/main/ets/interop/RemoteVideo.ets`；只有 ArkTS 接口的能力经 `OhosPlatformBridge` 调 `interop/PlatformBridge.ets`：`OhosLanNetwork`、只写的 `OhosClipboard`、设备名与刷新率；共享屏幕 `OhosScreenShareHost`）
- Android 被控（ADR-026）：`shared` 的 `controlled/`（宿主接口 `ControlledHost`、鼠标变手势 `TouchGestures`、按键变文字 `HidText`）；`androidApp` 的 `AndroidControlledHost`（授权与会话的衔接）、`ScreenProjection`（唯一的虚拟显示器）、`ScreenCaptureService`（前台服务与通知）、`ControlAccessibilityService`（不读屏幕内容，显示浮条）、`AccessibilityInjector`
- 文件传输的界面与宿主（ADR-041）：`shared` 的 `ui/files`（`FilesState` 两栏的状态与发送取回、`FilePaneState` 一栏的浏览与选择、`FilesScreen` 桌面窗口的内容与手机整页、`TransferList`、`DeleteDialog`）；宿主接口 `FilesHost`；删除在桌面移到废纸篓 `DesktopTrash`；经剪贴板收到的文件放在缓存里，由 `ClipboardStaging` 清理；读写：桌面与 Android 共用 `jvmAndAndroidMain/files/DiskFiles`，iOS 与鸿蒙共用 `commonMain/files/SandboxFiles`（只有自己的文件夹，路径从 `/` 开始）；iOS 的系统相册在 `commonMain/files/PhotoFiles`（路径从 `photos:/` 开始，规则）与 `iosMain/IosPhotoLibrary`（PhotoKit）；各平台的 `DesktopFilesHost`（拖入）与 `DesktopPlaces`、`AndroidFilesHost`、`IosFilesHost`、`OhosFilesHost`
- 会话与窗口（ADR-042）：`shared` 的 `ui/session`：`Connector` 发起一次连接（首页一个，每个标签各一个）、`RemoteSession` 连上的会话、`OpenSessions` 桌面上开着的窗口与标签（手机与网页只有 `App` 里的 `single`）、`SessionWindows` 标签条与各窗口的内容；宿主接口 `AppWindows`，桌面实现 `jvmMain/background/DesktopWindows`；连接前选的用途 `ConnectPurpose`，只传文件的会话 `granted.filesOnly`；Android 只传文件时的前台服务 `FileSessionService`
- 隐私屏（ADR-034）：`shared` 的 `PrivacyGuard`（什么时候盖、谁说了算）、`ui/controlled/PrivacyCover`（画面，设置里的预览同一个）、`jvmMain/ui/controlled/DesktopPrivacyHost`（选图与离屏绘制）；`native/engine/src/privacy` 与 `platform/{apple,windows}/privacy_screen_*`（盖住屏幕、从采集里排除、锁屏）；自动解锁（ADR-035，只有 macOS）：`shared` 的 `AutoUnlock`、`native/engine/src/session`
- 开机后自动启动：`Autostart` 接口与 `jvmMain/system/DesktopAutostart`（LaunchAgent、Run 注册表项、XDG autostart），只以系统的登记为准
- 版本更新（ADR-037）：`shared` 的 `update/`（`GitHubReleases` 查最新版本、`HttpPackageDownloader` 断点续传与校验、`UpdateManager` 状态），安装由宿主提供：`jvmMain/update/DesktopUpdateInstaller`（DMG 换应用、msiexec；macOS 换之前由 `SecretHandover` 把钥匙串里的机密交给新版本，ADR-039）、`androidMain/update/AndroidUpdateInstaller`；Web 看 `version.json`（webApp 构建生成）；弹窗在 `ui/update`
- `server`：Ktor 模块 `gorcModule()`
- `native/engine/include/gorc/engine.h`：C API；`src/api`（入口）、`src/transport`（libdatachannel：回环自检、对端连接 peer.cpp）、`src/rtp`（主控端视频包的排序、NACK 补包、组帧 `frame_assembler.hpp` 与传输层反馈 `twcc.hpp`；被控端匀速发送、重传与积压处理 `video_send_handler`）、`src/cc`（带宽估计 `bandwidth_estimator.hpp`，纯逻辑）、`src/audio`（声音 ADR-045：Opus 收发、抖动缓冲 `jitter_buffer.hpp`，纯逻辑；各平台的采集与播放在 `src/platform` 的 `audio_*`）、`src/clipboard`（剪贴板变化计数，macOS 上写文件列表）、`src/video`（视频接口、`annexb.hpp` 码流切分、`frame_size.hpp` 编码尺寸与 H.264 level 上限、`display.hpp` 显示器枚举）、`src/cursor`（光标形状对象与缓存，`gorc_cursor_*`）、`src/input`（输入注入接口）、`src/util`（日志脱敏、SIGPIPE、`clock.hpp` 引擎单调时钟）、`src/platform`（安全存储；android/ 的 AMediaCodec 解码到 Surface、Surface → ANativeWindow 的 JNI、被控端的虚拟显示器采集与编码 `video_source_android`；ohos/ 的 OH_VideoDecoder 解码到 XComponent 的窗口、被控端的 AVScreenCapture 采集与编码 `screen_share_ohos` / `video_source_ohos`；apple/ 的 iOS 画面源 `video_source_ios`、macOS 显示器枚举、采集、编解码、渲染、CGEvent 输入注入与 JAWT 图层；windows/ 的显示器枚举（`display_windows`，\\.\DISPLAYn 的 n 为显示器 id）、DXGI 采集、Media Foundation 编解码、D3D11 呈现、SendInput 与 JAWT HWND；linux/（ADR-036）的 X11 采集 `screen_capture_x11`、系统门户 `portal_session` 与 PipeWire 采集、GStreamer 编解码与呈现、XTest / 门户输入与粘贴文字 `paste_text`、钥匙环、JAWT X11 窗口；`jawt_bridge.hpp` 两端共用）、`src/jni`、`test/`（ctest）
- `tools/native/`：各平台引擎构建；`tools/ios/`、`tools/harmony/`：未签名安装包；`tools/linux/`：Ubuntu 编译依赖与 `.deb`；`tools/macos/`：DMG 与签名证书；`tools/server/`：服务端安装包
