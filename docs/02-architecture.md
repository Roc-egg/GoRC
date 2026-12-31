# 技术架构

文档状态：开发基线 v0.1（B0）
更新日期：2026-12-24
关键决策：ADR-002（KMP+CMP）、ADR-003（原生数据面）、ADR-004（libdatachannel）、ADR-005（拥塞控制）、ADR-009（连接路径）、ADR-010（Ktor 信令）

## 1. 总体架构

```text
┌────────────────────────────── 客户端（六端） ──────────────────────────────┐
│                                                                          │
│  平台宿主   androidApp │ iosApp │ harmonyApp │ desktopApp │ webApp          │
│  (薄壳)     Activity    SwiftUI   ArkTS+NAPI   JVM Window   Wasm 入口       │
│                 │          │          │            │           │          │
│  ┌──────────────▼──────────▼──────────▼────────────▼───────────▼───────┐  │
│  │ shared  Compose 界面（首页 / 会话 / 设备 / 设置）+ 应用装配              │  │
│  ├─────────────────────────────────────────────────────────────────────┤  │
│  │ core:session  会话编排：状态机、超时、重连、画质控制器                    │  │
│  │ core:protocol 信令 / 握手 / 控制消息（JSON）+ 实时二进制帧               │  │
│  │ core:crypto   SPAKE2+ 流程、密钥派生、Sealed 消息（原语走 CryptoProvider）│  │
│  │ core:media    画质策略（自动/流畅/原画）、媒体统计                       │  │
│  │ core:rtc      WebRTC 抽象（RtcEngine / RtcPeer / RtcDataChannel）       │  │
│  │ core:model    设备码、平台能力、编码、权限、链路等领域模型               │  │
│  └───────────────┬──────────────────────────────────────┬──────────────┘  │
│        JNI / cinterop（控制、回调）                  浏览器 API（Web）        │
│  ┌───────────────▼──────────────────────────┐  ┌────────▼───────────────┐  │
│  │ native: libgorc_engine（C++17，C API）      │  │ RTCPeerConnection      │  │
│  │ 传输 libdatachannel · TWCC/GCC · RTP H.26x  │  │ <video> · WebCrypto    │  │
│  │ 采集 · 硬件编解码 · 渲染 · 输入注入 · OpenSSL │  │ @noble/curves|hashes   │  │
│  └───────────────┬──────────────────────────┘  └────────┬───────────────┘  │
└──────────────────┼──────────────────────────────────────┼──────────────────┘
                   │  ① 信令 wss（加密握手）  ② 媒体/数据 DTLS-SRTP/SCTP over ICE
        ┌──────────▼───────────┐            ┌──────────────────────┐
        │ server：Ktor 信令服务   │            │ TURN 中继（coturn）     │
        │ 设备登记·在线·转发·凭据 │            │ 只转发密文             │
        └──────────────────────┘            └──────────────────────┘
```

核心原则：**视频帧永不进入 Kotlin**。Kotlin 负责“决定做什么”（信令、握手、权限、画质目标、输入事件编码），原生引擎负责“每一帧每一包怎么做”。

## 2. 仓库结构与模块依赖

```text
GoRC/
├── build-logic/          Gradle 约定插件：gorc.kmp.library、gorc.kmp.compose
├── core/
│   ├── log/              日志接口与脱敏工具（docs/05 §6），所有模块可用
│   ├── engine/           原生引擎的 Kotlin 绑定：JNI（Android、桌面）、cinterop（iOS、鸿蒙）；Web 无原生引擎
│   ├── storage/          应用目录、文档存储（JSON / IndexedDB）、平台安全存储、滚动日志文件
│   ├── model/            领域模型（无平台依赖，服务端也用）
│   ├── protocol/         线协议（服务端也用）
│   ├── crypto/           E2EE 协议流程 + CryptoProvider 接口；设备身份 IdentityKeyStore 的各平台实现（B2）
│   ├── signal/           信令客户端：WebSocket（Ktor）、认证、心跳、重连、在线查询、消息转发（B2）；局域网发现与直连信令（ADR-024，桌面）
│   ├── rtc/              WebRTC 抽象；各平台 actual 在 B4 加入
│   ├── media/            画质策略、统计
│   └── session/          会话状态机与编排
├── shared/               Compose 界面 + 应用装配；iOS Shared.framework、鸿蒙 libkn.so
├── androidApp/           Android 宿主（com.go.rc）
├── iosApp/               Xcode 工程（SwiftUI 宿主；V1 增加 ReplayKit 广播扩展）
├── harmonyApp/           DevEco 工程（ArkTS 宿主 + NAPI 胶水）
├── desktopApp/           Compose Desktop（Windows / macOS / Linux）
├── webApp/               Kotlin/Wasm 浏览器入口
├── server/               Ktor 信令服务
├── native/               原生引擎 libgorc_engine（CMake）
├── deploy/               docker compose：信令 + Caddy + coturn，一键安装与更新脚本
├── docs/                 产品、架构、协议、规范、计划、ADR
└── tools/                构建、打包、测试脚本
```

依赖规则（违反即为评审阻断项）：

| 模块 | 允许依赖 | 禁止 |
|---|---|---|
| core:log | — | 任何其他模块 |
| core:engine | log | 其他 core 模块、UI；在这个模块之外调用 JNI/cinterop |
| core:storage | log、engine（仅桌面与鸿蒙的安全存储实现） | protocol、crypto、rtc、UI |
| core:model | kotlinx-serialization | 任何其他模块、平台 API |
| core:protocol | model | crypto、rtc、UI |
| core:crypto | model、engine、storage | rtc、UI；自行实现密码算法 |
| core:signal | model、protocol、crypto（只用 IdentityKeyStore 接口） | rtc、media、UI |
| core:rtc | model、protocol、engine（仅有原生引擎的平台） | crypto、UI |
| core:media | model | rtc、UI |
| core:session | 以上全部 | Compose、平台宿主 |
| shared | core:* | 直接调用 JNI/cinterop（必须经 core:engine 等模块的 Kotlin 接口） |
| server | model、protocol | crypto 以外的客户端模块 |
| 平台宿主 | shared；androidApp 另依赖 core:engine（实现屏幕采集桥 `AndroidScreenHost`） | 业务逻辑（宿主只做窗口、权限、生命周期桥接） |

所有模块都可以依赖 `core:log`，表中不再逐一列出。B2 起 `core:crypto` 依赖 `core:engine`（Ed25519 等原语）与 `core:storage`（身份私钥存安全存储），B4 起 `core:rtc`（原生 `RtcEngine`）依赖 `core:engine`，ADR-024 起 `core:session` 依赖 `core:signal`（局域网直连的连接与地址类型，`LanPeerTransport`）。

目标平台由约定插件统一声明：默认构建 `android + iosArm64 + iosSimulatorArm64 + jvm + wasmJs`；鸿蒙构建 `android + iosArm64 + iosSimulatorArm64 + ohosArm64`。

## 3. 各平台实现

总表（✅ 已有，B# 为计划批次，见 docs/06）：

| 平台 | 界面宿主 | 引擎绑定 | 屏幕采集 | 硬件编码 | 硬件解码与渲染 | 输入注入 | 安全存储 | 局域网发现 |
|---|---|---|---|---|---|---|---|---|
| Android | Activity + Compose ✅ | JNI | MediaProjection → VirtualDisplay → 编码器输入 Surface ✅ | AMediaCodec ✅ | AMediaCodec → SurfaceView 的 ANativeWindow ✅ | AccessibilityService `dispatchGesture` ✅ | Android Keystore | NsdManager |
| iOS | SwiftUI + ComposeUIViewController ✅ | cinterop（静态库） | ScreenCaptureKit（27 起）/ ReplayKit 广播扩展 ✅ | VideoToolbox | AVSampleBufferDisplayLayer | — | Keychain | Network.framework |
| HarmonyOS | ArkTS + CPF Compose ✅ | cinterop（`libkn.so` 链接引擎） | OH_AVScreenCapture ✅ | OH_VideoEncoder ✅ | OH_VideoDecoder → XComponent 的 OHNativeWindow | V1.0 后：系统输入注入（ADR-013/021） | HUKS / Asset Store Kit | `@ohos.net.mdns` |
| Windows | Compose Desktop（JVM）✅ | JNI | DXGI Desktop Duplication ✅（WGC 兜底） | Media Foundation 硬件 MFT（NVENC/QSV/AMF），没有时用系统的软件编码（代码完成，真机待验证） | Media Foundation 解码（DXVA，没有时用软件）→ D3D11 视频处理器 → DXGI 交换链（DXVA 真机待验证） | SendInput ✅ | DPAPI | dns_sd / jmDNS |
| macOS | Compose Desktop（JVM）✅ | JNI | ScreenCaptureKit ✅ | VideoToolbox ✅ | VideoToolbox → AVSampleBufferDisplayLayer ✅（后续评估 CAMetalLayer） | CGEvent（辅助功能授权）✅ | Keychain | dns_sd |
| Web | Kotlin/Wasm ComposeViewport ✅ | 浏览器 API | —（不做被控） | — | RTCPeerConnection → `<video>` | — | 不可导出的 WebCrypto 密钥 + IndexedDB | — |

### 3.1 Android

- 被控的画面（ADR-026，已实现）：`video_source_android.cpp` 建好 AMediaCodec 编码器的输入 Surface，经 `AndroidScreenCapture`（core:engine，JNI 回调）交给宿主的 `ScreenProjection` 挂到虚拟显示器上，采集到编码零拷贝。采集线程每 250 ms 看一次屏幕尺寸，旋转后按新尺寸重建编码器；虚拟显示器只在内容变化时出帧，静止画面上收到关键帧请求 200 ms 仍没有输出时重建编码器，系统会把当前画面完整合成一次。编码器不接受低延迟参数时退回只有必需键的格式。
- 被控的授权：用户点“接受”后引擎请求采集，宿主弹出系统的共享屏幕授权（限定整个屏幕），允许后启动 `mediaProjection` 类型的前台服务 `ScreenCaptureService` 再取得 `MediaProjection`；会话层每 0.5 秒复查，允许后自动开始推流。每次会话都要确认，因此不支持无人值守。
- 被控的操作：`AccessibilityInjector` 把键鼠换成 `dispatchGesture` 的连续手势（顺序与合并规则在共享的 `TouchGestures`，有单元测试）、系统导航与无障碍输入法接口（API 33+）。无障碍服务 `ControlAccessibilityService` 不能读取窗口内容，会话期间显示浮条并保持亮屏。
- 被连接：`AndroidLanNetwork` 用 `NsdManager` 发布 `_gorc._tcp`，`LanSignalServer`（Ktor CIO，与桌面共用）监听 `/v1/lan`。应用在后台时会被系统冻结，只有在前台或会话中才连得上。
- 主控（B8，已实现）：`AndroidView(SurfaceView)` 嵌入 Compose，`SurfaceHolder` 回调里经 JNI（`AndroidVideoSurface`，`ANativeWindow_fromSurface`）把 Surface 交给引擎；引擎用 `AMediaCodec` 解码直接输出到它（`video_renderer_android.cpp`）：解码器按关键帧前的 SPS 建立（宽高取自 SPS，csd-0/csd-1 为参数集），设 `low-latency=1` 与厂商低延迟键，不攒帧；Surface 销毁时同步摘下目标。画面的等比放置、缩放与平移由共享的 `TouchRemoteView` 改 SurfaceView 的布局位置完成（SurfaceView 对图层变换支持不可靠）。
- 局域网发现：系统 `NsdManager` 浏览 `_gorc._tcp`（`AndroidLanNetwork`，由宿主创建后经 `AppEnvironment` 交给共享代码），不需要组播锁；出站直连与桌面相同。
- 局域网权限：Android 17 起（targetSdk 37）访问局域网要 `ACCESS_LOCAL_NETWORK` 运行时授权，`MainActivity` 在第一次启动时申请，局域网发现等用户答复后才开始。没有授权时系统只放行用户在“选择要连接的设备”窗口里选过的设备，手动输入或粘贴的其他局域网地址、WebRTC 的局域网候选都会超时；拒绝后不再浏览局域网设备，要到系统设置里重新允许（2026-12-22 荣耀 Magic8 真机验证）。
- 剪贴板：Android 12 起每读一次别的应用复制的内容都会提示“已粘贴”，所以不轮询读取，改为监听剪贴板变化、变了读一次（`AndroidClipboard`）；会话开始前的内容从不读取。图片在剪贴板里只能是一个地址：收到的写进缓存文件夹，经 `FileProvider` 交给粘贴的应用（系统只临时允许它读这一个文件）；本机复制的图片不是 PNG、JPEG 时转成 PNG。
- 文件（ADR-041）：与桌面共用 `DiskFiles`（java.nio），直接按路径读写共享存储。Android 11 起要用户打开“所有文件访问权限”（`MANAGE_EXTERNAL_STORAGE`，只能去系统设置里开，回到应用时重新检查），更早的系统是读写存储的运行时授权。收到的经 `MediaScannerConnection` 登记，相册里才看得到。主控端切到后台约十秒后被系统冻结，传输随连接中断，回来后重连续传；超过重连时限会话就结束了。
- 声音（ADR-045）：`ScreenProjection.audioRecord` 用共享屏幕的授权建 `AudioRecord`，`AndroidAudioCapture`（core:engine）一个线程读出来送进引擎；播放用 AAudio。系统把截取播放的声音也归在“录制音频”里，在共享屏幕的弹窗之前先问一次；拒绝了照常共享画面。
- 对方只传文件时（ADR-042）没有共享屏幕，由 `dataSync` 类型的前台服务 `FileSessionService` 让会话在后台存活；Android 15 起系统限制它一天最多 6 小时，到时停掉服务，会话还在。应用在后台时系统不让启动前台服务，这时照常传，只是可能很快被暂停。
- 被控的权限：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MEDIA_PROJECTION`、`FOREGROUND_SERVICE_DATA_SYNC`；`POST_NOTIFICATIONS` 只在没有开启无障碍服务（没有浮条）的会话里申请；无障碍服务受 `BIND_ACCESSIBILITY_SERVICE` 保护。
- ABI：`arm64-v8a`（真机）、`x86_64`（模拟器）。

### 3.2 iOS

- 主控（B8，已实现）：`UIKitView` 承载一个不参与交互的 `UIView`（触摸交给上层 Compose 的手势层），它自己的 `CALayer` 交给引擎；引擎与 macOS 共用 `video_renderer_apple.mm`——VideoToolbox 解码后以 `DisplayImmediately` 送进挂在该图层里的 `AVSampleBufferDisplayLayer`。iOS 的 `CALayer` 没有 `autoresizingMask`，子图层在视图的 `layoutSubviews` 里跟随尺寸。引擎的对象文件以 `-fmodules` 编译，自动链接 VideoToolbox 等框架，Xcode 工程不用改链接设置。
- 主控的局域网发现：`NSNetServiceBrowser` 浏览并解析出 IPv4 与 TXT（NWBrowser 拿不到地址）；Info.plist 已声明 `NSBonjourServices` 与本地网络用途，`NSAllowsLocalNetworking` 允许明文 `ws://` 连局域网。
- 剪贴板：iOS 14 起每读一次别的应用复制的内容都会提示“已粘贴”，所以先比较 `changeCount`（读它不提示），变了才读文字或图片；HEIC 等格式转成 JPEG。
- 文件（ADR-041）：应用只能读写自己的 Documents，`SandboxFiles` 以它为根；`UIFileSharingEnabled` 与 `LSSupportsOpeningDocumentsInPlace` 让它出现在“文件”应用里。别处的文件经 `UIDocumentPickerViewController` 复制进来（`IosFilesHost`）。
- 相册（ADR-041）：路径以 `photos:/` 开头，规则（相簿、按月份、重名编号）在共用的 `PhotoFiles`，问系统的部分在 `IosPhotoLibrary`（PhotoKit，要完整的读写权限）。文件名在 iOS 27 上随照片批量取来（`prefetchAssetExtendedMetadata`），更早的系统只能从 `PHAssetResource` 逐张问，到 20 秒为止；大小没有批量的接口，从最新的问起，只花 1.5 秒，剩下的不显示。一次最多列最新的 3000 张。系统不给照片的路径，要发的先整批导出到临时文件夹，传完或取消就删；原件只在 iCloud 上时，导出时会先下载。
- 画面方向：`SCStream` 总是按屏幕出厂的方向给画面。只照帧上标的方向转不行（iPhone Duo 展开后，照它转出来的画面仍是横躺的），所以 GoRC 在前台时按界面的坐标系（`coordinateSpace` 与 `fixedCoordinateSpace`）算要转多少，切到别的应用后按之前记住的对应关系换算。方向或尺寸变化时日志记一行。
- 编码会话会被系统收回：切到别的应用后，VideoToolbox 对之后的每一帧都报 `kVTInvalidSessionErr`。`H264Encoder` 自己重建，从关键帧接着编；屏幕静止时没有新的帧，`video_source_ios` 用留着的最后一帧补上。
- 开发联调：`SIMCTL_CHILD_GORC_DEBUG_CONNECT="局域网地址：127.0.0.1:21901 临时密码：test2345" xcrun simctl launch booted com.go.rc` 启动后自动连接（`AppEnvironment.debugConnect`，只省去主控端的输入，被控端照常确认；普通用户无法设置启动环境变量）。
- 被控（只共享画面，iOS 27 起，ADR-032）：`ScreenCapturer.swift` 弹系统的共享窗口并用 `SCStream` 采集，会话在主应用里，`IosScreenShareHost` 衔接；靠 `UIBackgroundModes` 的 `screen-capture` 在后台继续。
- 被控（iOS 27 以下）：主应用接受连接后由 Broadcast Upload Extension（`iosApp/BroadcastExtension`）接手会话，受约 50 MB 内存上限约束。在新系统上验证这条路径：`xcrun devicectl device process launch --environment-variables '{"GORC_FORCE_BROADCAST":"1"}' …`。Swift 把每帧直接送进引擎（`gorc_screen_frame_submit` → `video_source_ios.mm` 缩放、转正、编码），Kotlin 部分是 `BroadcastController` 装配的 `AppServices`。与主应用共用钥匙串访问组（`IosSharedData`），状态与确认请求走本机连接（core:signal 的 `LocalLink`）。
- 引擎以静态库交付，`shared` 的 cinterop 定义链接它，最终进入 `Shared.framework`。
- 分发：未签名 IPA（ADR-022），用户重签后安装。重签工具会改写 Bundle ID 与团队前缀，代码运行时再取，不写死；广播扩展重签后能否工作由 Spike S8 验证。

### 3.3 HarmonyOS

- 构建：`./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp` 产出 `libkn.so`、`libkn_api.h` 与 Compose 资源并复制进 `harmonyApp/entry`，再由 DevEco/hvigor 打包 HAP（详见 §9）。
- 引擎：用 DevEco 自带的 OpenHarmony NDK（CMake + clang）交叉编译为 `libgorc_engine.so`，随 HAP 放入 `entry/libs/arm64-v8a`；Kotlin 通过 cinterop 调用，`libentry.so`（NAPI 胶水）负责把 ArkTS 侧对象（XComponent 的 NativeWindow、屏幕采集授权结果）交给 Kotlin/引擎。
- 只有 ArkTS 接口的系统能力经平台桥提供：`Index.ets` 创建 `PlatformBridge`（`entry/src/main/ets/interop/PlatformBridge.ets`）作为 `MainArkUIViewController` 的第三个参数，Kotlin 侧 `OhosPlatformBridge`（shared 的 ohosMain）在 ArkTS 主线程上调用它：mDNS 浏览、写剪贴板、设备型号名、屏幕刷新率。napi 只能在主线程调用，别的线程（会话事件循环写剪贴板）经 `Dispatchers.Main` 转过去。
- 主控渲染（B8，已实现，Spike S3 的鸿蒙部分已验证）：`harmonyApp` 注册一个 ArkTS 构建器 `gorc_remote_video`（`entry/src/main/ets/interop/RemoteVideo.ets`，SURFACE 类型的 `XComponent`，不响应触摸），共享界面经 Compose 的 `ArkUIView` 放置它（与组件库自带的相机预览同一做法）。XComponent 加载后经 `parameter` 里的 JS 回调把 surfaceId 交给 Kotlin，`OH_NativeWindow_CreateNativeWindowFromSurfaceId` 换成 `OHNativeWindow` 交给引擎；引擎用 `OH_VideoDecoder` 异步回调模式解码，`OH_VideoDecoder_SetSurface` 直接输出（`video_renderer_ohos.cpp`，开 `OH_MD_KEY_VIDEO_ENABLE_LOW_LATENCY`）。融合渲染下原生组件按 Compose 的绘制顺序叠放，光标与手势层画在它上面。
  - 不能用 C 接口建的原生节点（`ArkUINodeHandle`）：融合渲染没有提供它需要的 BACK 容器，组合时直接抛异常。
- 局域网发现（B8）：`@ohos.net.mdns` 浏览 `_gorc._tcp`，ArkTS 解析出地址、端口与 TXT 后以 JSON 交回，Kotlin 的 `OhosLanNetwork` 按 docs/03 §10 校验；发布也用系统 mDNS，监听用与桌面、Android 共用的 `LanSignalServer`。
- 剪贴板（B8）：只写不读（docs/03 §9.4），图片由 ArkTS 解码成 PixelMap 再写——读系统剪贴板要受限权限 `ohos.permission.READ_PASTEBOARD`（system_basic，需单独申请并经上架审核）或用户点系统的“粘贴”安全控件 `PasteButton`。对方复制的文本写进本机；本机的文本用软键盘自带的粘贴输入给对方（经输入通道打字），首页的连接信息也用输入框的系统粘贴。`PasteButton` 放进会话工具栏（经 ArkUIView）待后续评估。
- 文件（ADR-041）：`DocumentViewPicker` 的 DOWNLOAD 模式让用户允许一次，之后应用能一直读写“下载”里以包名命名的文件夹，`SandboxFiles` 以它为根；重装后要重新允许。别处的文件经同一个选择器选中、复制进来（`OhosFilesHost` 与 `PlatformBridge.ets`）。
- 被控（只共享画面，ADR-031）：`screen_share_ohos` 用 `OH_AVScreenCapture` 采集、GPU 缩放，`video_source_ohos` 用 `OH_VideoEncoder` 编码；`OhosScreenShareHost` 在用户允许后申请长时任务，用户从系统胶囊停止时结束会话。远程触控与按键（ADR-013）的注入 API、受限权限申请与上架要求由 Spike S4 落实。
- 权限：局域网发现只需已有的 `ohos.permission.INTERNET`（2026-12-18 真机验证，不需要 `GET_WIFI_INFO`）；屏幕采集与输入注入权限随被控端一起申请。

### 3.4 桌面 JVM 宿主（Windows / macOS / Linux 共用）

- Compose Desktop 应用，jpackage 打包为 MSI / DMG，内置 JRE 21（MSI 改过安装模板，docs/05 §9）。
- 引擎经 JNI 加载（`System.load` 从应用目录加载对应平台的动态库），JNI 绑定类与 Android 共用一份 Kotlin 代码（`jvmAndAndroidMain` 中间源集，B1 建立）。
- 远程画面：`SwingPanel` 承载重量级 AWT `Canvas`（`shared` 的 `RemoteVideoSurface`），经 JAWT 取得原生渲染目标交给引擎直接渲染：
  - macOS（ADR-023 P2 已实现）：core:engine 的 `DesktopVideoLayer` 经 JAWT 取得窗口根图层（`JAWT_SurfaceLayers.windowLayer`），在其中加一个宿主 `CALayer`，位置按组件在根面板中的位置下发（与 Compose 自己的 Skiko 图层做法相同；不用 `JAWT_SurfaceLayers.layer`，它按含标题栏的窗口坐标定位）。引擎的视频接收器在宿主图层里加一个铺满的 `AVSampleBufferDisplayLayer`。libjawt 在运行时 `dlsym`，不在链接期依赖。
  - Windows（ADR-023 P4 已实现）：`DesktopVideoLayer` 经 JAWT 取重量级 Canvas 自己的子窗口 HWND（`JAWT_Win32DrawingSurfaceInfo.hwnd`），引擎在其上建 flip 模型交换链，位置、大小、显隐都由 AWT 管，不需要另外下发图层位置。桌面入口设置 `sun.awt.noerasebackground=true`，避免 AWT 用 GDI 擦背景与交换链画面互相覆盖。jawt.dll 运行时加载。
  - 开始接收与挂图层分两个入口：会话层连上后调 `RtcPeer.startVideoReceiver()`（只确保在解码，不动渲染目标），画面组件出现、消失时调 `setVideoRenderTarget(handle / 0)`。两者会同时到达，`NativeRtcPeer` 记下最新目标并在调用引擎后复核，引擎的开始、停止整段串行，所以最终生效的总是最后设置的目标。原先两者共用“0 = 只解码 / 摘下”，同时到达时会把刚挂上的窗口摘掉（Windows 白屏）。
  - 重量级图层之上无法叠加 Compose 内容（“空域”问题），会话工具栏放在画面外的上方（docs/01 §8.2，ADR-028）。要悬浮在画面上的用单独的小窗口：全屏时的工具栏是 `TopOverlayWindow`，统计是 `PictureOverlayWindow`。它们属于主窗口、无边框、不抢焦点，跟着主窗口进同一个全屏空间；收起时整个窗口隐藏，那一块才点得到画面。macOS 会把显示着的窗口都挪到菜单栏下面，菜单栏收起了也一样，所以引擎替它重写 `constrainFrameRect:toScreen:`，让它始终贴着主窗口的上边。macOS 还记得小窗口原来在哪个桌面，进出全屏时要关掉旧的、等动画结束再开新的，否则会把人从全屏里拉回桌面。
  - Windows 的全屏不用 Compose 的 `WindowPlacement.Fullscreen`：它是 AWT 的独占全屏，标题栏还在、要独占显卡，失去焦点就最小化，与画面自己的交换链、远程软件的屏幕采集冲突，窗口会退回原来的大小而内容仍按整个屏幕排版。改由引擎去掉边框、铺满所在的显示器（`borderless_window.cpp`），与浏览器的全屏一样；这时 Compose 仍以为是普通窗口，是否全屏以 `DesktopFullscreen.active` 为准。
  - AWT 在 macOS 上总是先把按键交给系统输入法，`enableInputMethods(false)` 只是不理会结果，中文输入法照样弹出候选条；画面取得焦点时，引擎让 AWT 视图的 `inputContext` 返回 nil（`input_method_macos.mm`）。
- 被控浮条：`ControlledFloatingBar`（`shared` 的 jvmMain）是单独的置顶、无边框、不抢焦点的小窗口，会话期间一直显示，不随应用窗口最小化；经 `ControlledIndicator` 与共享代码衔接，Android 的悬浮窗实现同一个接口（ADR-027）。macOS 上别的应用全屏时它不在那个空间里，这时由系统菜单栏的屏幕录制标记提示。
- 剪贴板：`AwtClipboard`（`shared` 的 jvmMain）读写系统剪贴板的文本与图片，会话层每 500 ms 问一次引擎的 `gorc_clipboard_change_count`，变了才读，经 `gorc-aux` 同步（docs/03 §9.4、ADR-043）。剪贴板被别的程序占用时按“暂时读不到”处理，下一轮再试。
- 声音（ADR-045）：`audio_source_macos.mm` 单独开一条 ScreenCaptureKit 采集流，`audio_windows.cpp` 用 WASAPI 环回，`audio_linux.cpp` 经 GStreamer 的 PulseAudio 元件录默认输出的监听源；播放分别用音频单元、WASAPI 共享模式与同一套 GStreamer 元件。默认设备变了都会跟过去。
- 剪贴板里的文件（ADR-044）：会话层的 `ClipboardFiles` 决定粘贴的按键要不要拦下、什么时候替用户按；传输借用 `FileTransfers`，收到的放在缓存目录的 `clipboard-files/` 里，由 `ClipboardStaging` 清理。读用 AWT；写在 macOS 上由引擎的 `gorc_clipboard_set_files` 完成——AWT 写的是以 0 分隔的路径，访达不认。
- 文件（ADR-041）：`DiskFiles` 读写磁盘，`DesktopPlaces` 找常用文件夹与磁盘——Windows 的桌面、文档常被 OneDrive 挪走，经 PowerShell 问系统（只问一次）；Linux 读 `user-dirs.dirs`；断开的网络磁盘问容量会卡很久，两秒没有答复就不显示容量。从系统文件管理器拖入在 `DesktopFilesHost`。
- 控制窗口与文件窗口（ADR-042）：共享代码的 `OpenSessions` 记着开了哪些会话、在哪个窗口的哪个标签，`sessionWindows()` 每次给出现在该开着的窗口，经 `AppWindows` 交给宿主的 `DesktopWindows`。
  - 窗口在 `application {}` 这一层打开，与主窗口并列，不放在主窗口的界面里：主窗口收起后它里面的界面每秒只推进约 4 次（ADR-038）。
  - 每个控制窗口各有一个 `DesktopFullscreen`（全屏、悬浮的工具栏与统计、标签的菜单），快捷键只管正在用的那个窗口。
  - 切换标签会换一块画布，解码不停。换上新的图层后先补最近一帧：对方画面静止时不会再来新的帧，否则会一直黑着（`video_renderer_apple`，Windows 与 Linux 的呈现本来就会重画）。
- 键盘全量转发：会话窗口聚焦时由引擎安装系统级键盘钩子（Windows `WH_KEYBOARD_LL`、macOS `CGEventTap`），以便转发 Alt+Tab、Win/Cmd 等组合键。

### 3.5 Windows、macOS 与 Linux 平台层

**Windows**
- 采集：DXGI Desktop Duplication（低延迟、可配合 SYSTEM 服务采集安全桌面），按脏矩形判断是否有变化；Windows.Graphics.Capture 作为兼容兜底。光标单独获取形状与位置，不画进画面。
- 编码：Media Foundation 硬件编码 MFT，D3D11 纹理直接输入；低延迟模式、无 B 帧、帧内刷新（参数见 docs/04 §5）。厂商 SDK（NVENC/AMF/QSV）直连作为后续优化项。
- 解码与渲染：D3D11 视频解码（DXVA）到纹理，flip-model 交换链 + 可等待对象呈现；HEVC 不依赖需另装的系统扩展（Spike S5）。
- 输入：`SendInput`（扫描码 + Unicode 文本）；Ctrl+Alt+Del 需 V1.x 的 SYSTEM 服务调用 `SendSAS`。普通权限的进程操作不了以管理员身份运行的窗口（UIPI），而且 `SendInput` 不报错；`gorc_input_obstacle` 比较前台窗口与本进程的完整性级别，查出来告诉主控端（docs/01 §8.4）。
- ADR-023 P4 的实现（先走通、再优化）：
  - 推流中调整参数（docs/04 §3.6）：采集线程在每轮循环开始时应用新参数——尺寸变化只重建缩放转换与编码器（桌面画面的副本保留，静止画面也能立即按新尺寸重编），帧率变化重建编码器，只改码率时经 `CODECAPI_AVEncCommonMeanBitRate` 直接修改（编码器不支持时重建）。显卡视频处理器转换失败过一次后，之后改尺寸也直接走 CPU。
  - 采集线程：DXGI 桌面复制主显示器（`MOUSEEVENTF_ABSOLUTE` 的坐标也对应主显示器）→ 复制到自己的纹理并用 GDI（`IDXGISurface1::GetDC` + `DrawIconEx`）画上光标（主控端声明自己绘制光标后不再画，docs/04 §7 光标分离）→ D3D11 视频处理器缩放并转 NV12（BT.709 limited）→ 显卡的硬件编码器（见下）；没有可用的硬件编码器时读回系统内存，用 Media Foundation 系统自带的同步 H.264 编码 MFT（`AVLowLatencyMode`、CBR、无 B 帧、GOP 极长、按需 `AVEncVideoForceKeyFrame`），关键帧缺 SPS/PPS 时补上缓存的参数集。只在画面或光标变化时编码，按目标帧率限速；静止时每秒保活、收到 PLI 立即重编。复制失效（UAC 安全桌面、锁屏、分辨率变化）时重开，尺寸变化则重建编码器。显卡不支持视频处理器时退回 CPU 缩放与颜色转换。
  - 接收：解码线程上 Media Foundation 同步 H.264 解码 MFT（低延迟模式）。显卡支持时用显卡解码（DXVA），解码与呈现共用一个 D3D11 设备，解出的纹理直接交给视频处理器；否则软件解码到系统内存，经暂存纹理上传。视频处理器等比缩放并转 BGRA → `Present(0, 0)`；窗口缩放时即使画面静止也在 100 ms 内按新尺寸重画。没有渲染目标时只解码。
  - 视频处理器对纹理的要求因驱动而异（首次真机测试即遇到 `E_INVALIDARG`）：接收端输出视图建不起来就经中间纹理再复制，输入视图建不起来就换纹理绑定标志（DECODER → SHADER_RESOURCE → RENDER_TARGET → 无），仍失败退回 CPU 缩放与颜色转换；采集端失败同样退回 CPU 转换。失败的步骤与 HRESULT 记日志，后续按机型针对性优化。
  - `mfplat.dll` 延迟加载并在运行时探测：Windows Server 默认不装“媒体基础”，N/KN 版也可能缺失，此时视频接口返回 `GORC_ERR_NOT_SUPPORTED`，引擎其余功能照常。
  - 硬件编码（`h264_encoder_hw`，2026-12-29）：异步 MFT，由事件驱动。
    - 只用采集所在的那块显卡上的编码器（`MFTEnum2` 按显卡 LUID 查找，查不到再按厂商号筛选）：双显卡电脑上默认枚举会选到别的显卡，要么失败，要么每帧跨卡复制。那块显卡没有编码器时用软件编码，不跨卡复制。
    - 输入 4 张轮流用的 NV12 纹理，编码器里最多同时两帧；编码器忙时不提交，等它空出来再取最新的画面，不让旧画面排队。
    - 驱动好坏差别很大，创建时自检 3 帧：限时内一帧进一帧出，并能按要求出关键帧，做不到就不用。通过的“显卡 + 编码器 + 尺寸”在进程内记住，调整画质时不重复自检。
    - 运行中 2 秒没有输出或连续报错三次算故障：先重建一次，再坏就在这次采集里改用软件编码，从关键帧继续。所有等待都有上限，驱动卡死时采集线程放手离开。
    - 输出统一整理：关键帧以 SPS/PPS 开头，去掉 AUD 与填充。收发两端靠首个 RTP 包是 SPS 认关键帧，而硬件编码器常在最前面放 AUD。
  - 硬件解码的退路：先问显卡支不支持 H.264（不问的话系统解码器会悄悄改用软件，再把画面传进显存，更慢）；10 秒内出错 3 次、连续 10 帧没有画面或纹理画不上去时改用软件；显卡设备作废时换新设备接着用，第 3 次才放弃。
  - 环境变量 `GORC_SOFTWARE_CODEC=1` 让编码与解码都不用显卡，用来判断画面问题是不是硬件编解码引起的。日志写明用的是硬件还是软件、编码器与显卡的名称，以及硬件不可用的原因。
  - 后续优化：可等待交换链。

**macOS**
- 采集：ScreenCaptureKit（`SCStream`，主显示器，NV12 BT.709，按目标帧率设置 `minimumFrameInterval`），输出 `IOSurface` 直接送 VideoToolbox；只有内容变化时才有新帧，静止时用最后一帧每秒重编一次保活，收到 PLI 立即重编为关键帧。起始参数为长边 ≤ 1920、60 fps、12 Mbps，会话中按画质档位调整（docs/04 §3.6）：改码率直接设编码会话属性；改尺寸或帧率用 `updateConfiguration` 更新采集，编码器跟随实际送来的缓冲尺寸重建，配置生效前的旧尺寸帧照常编码；起始 `showsCursor=true`（光标画进画面），主控端声明自己绘制光标后改为 false（docs/04 §7 光标分离）。未授权“屏幕录制”时不调用 ScreenCaptureKit（避免意外弹窗），返回 `GORC_ERR_PERMISSION_DENIED`，由应用在合适时机调用 `gorc_screen_capture_permission(1)` 请求授权。
- 编码：VideoToolbox H.264（`EnableLowLatencyRateControl`、`RealTime`、禁止帧重排即无 B 帧、GOP 无限长只按需出 IDR），输出由 AVCC 改写为 Annex-B，关键帧前带 SPS/PPS，送 libdatachannel 的 `H264RtpPacketizer`（另挂 `RtcpSrReporter`、`RtcpNackResponder`、`PliHandler`）。HEVC 以系统实际支持为准（后续）。
- 解码与呈现：`H264RtpDepacketizer` 组帧 → 专用串行队列上的 `VTDecompressionSession`（硬件、实时）→ NV12 IOSurface 以 `DisplayImmediately` 送 `AVSampleBufferDisplayLayer`；从关键帧起播，等待关键帧期间与解码失败时丢帧并发 PLI（间隔 ≥ 300 ms）。`CAMetalLayer` 呈现（可关垂直同步）作为后续延迟优化项。
- 输入：`CGEventPost`，需要“辅助功能”授权；屏幕采集需要“屏幕录制”授权，引导用户到系统设置开启。

**Linux**（ADR-036，`native/engine/src/platform/linux`）
- 会话类型按 `XDG_SESSION_TYPE` 与 `WAYLAND_DISPLAY` 判断；两条路径取得的画面都是 BGRx，经同一条编码管线。
- X11：MIT-SHM 取整块显示器，XDamage 通知变化，按目标帧率限速，静止时每秒用最后一帧保活；光标由 XFixes 读取，主控端没有声明自己绘制时画进画面。显示器来自 XRandR。
- Wayland：`PortalSession`（GDBus）在一个门户会话里同时申请屏幕与输入。`gorc_screen_capture_permission(1)` 弹出系统授权，会话层每半秒查询一次，允许后自动开始推流（与 Android 相同）。每块显示器是一路 PipeWire 流，换显示器就是换流；会话真正结束时才关闭门户会话。授权凭据（restore token）存在应用数据目录，只能用一次，每次连接后换成新的。
- 编码：`appsrc → videoscale → videoconvert → 编码器 → h264parse → appsink`，输出 Annex-B，无 B 帧，去掉分隔符与附加信息，关键帧以 SPS 开头（发送端按此认关键帧）；改码率直接设属性，改尺寸或帧率重建管线。编码器逐个试启动，第一个成功的留用。
- 解码与呈现：`appsrc → h264parse → 解码器 → glimagesink / ximagesink`，不按时间戳等待；经 `GstVideoOverlay` 画进 JAWT 取得的 X11 窗口。没有渲染目标时只解码；换渲染目标只重建呈现的那条管线。
- 输入：X11 用 XTest，按键为 evdev 键码 + 8；Wayland 用门户的 `NotifyKeyboardKeycode`。门户的事件由一个线程逐个发送，等到答复再发下一个，避免乱序。文本：布局里有的字符按键输入，其余经剪贴板粘贴（`paste_text.cpp`）。
- 编译要在对应架构的 Linux 上进行（`tools/native/build.sh linux-x86_64 / linux-arm64`），以 Ubuntu 22.04 为基准，保证 glibc 与 GStreamer 的最低版本。

### 3.6 Web

- 只做主控端（ADR 平台矩阵）。B8 已实现，Spike S6 通过（2026-12-18，无头 Chrome 经局域网直连控制 `ManualControlledPeer`：SPAKE2+、1080p60 出画面、键鼠、剪贴板）。
- 传输：core:rtc 的 `BrowserRtcPeer`（`RtcEngine.wasmJs.kt`）用 Kotlin/Wasm 的 `js()` 片段调用 `RTCPeerConnection`，约定与原生引擎相同：5 条预协商数据通道（`negotiated: true` 与固定 id）、`addTransceiver('video', recvonly)`，`setCodecPreferences` 把 packetization-mode=1 的 H.264 排在最前（被控端挑 offer 里第一个可用的）。浏览器的 mid 是 `"0"`、`"1"`，被控端按媒体类型认视频轨，不要求 mid 为 `video`。远端描述设置前到达的候选先暂存；统计与链路类型每秒取一次 `getStats()`（异步）缓存给同步接口。
- 安全上下文：浏览器只在 https 与本机 localhost 页面提供 WebCrypto（设备身份的加密保存要用）。经 `http://<局域网 IP>` 打开时首页直接说明不能连接，不改用明文或内存保存来绕过：明文网页可被同网段的人篡改，临时密码与会话都保不住。开发时要从别的电脑打开开发服务器，可在那台电脑的 Chrome 里把该地址加进 `chrome://flags/#unsafely-treat-insecure-origin-as-secure`，只用于调试。
- 防 WebRTC 泄漏的扩展会去掉页面里的 `RTCPeerConnection`，此时 `platformRtcEngine()` 为 null、无法连接，首页提示用户关闭相应的扩展或设置。
- 画面：远端视频轨的 MediaStream 交给 `<video>` 元素（静音自动播放、`object-fit: contain`），经 Compose 的 `HtmlElementView` 放进画面区域，帧不经过 Kotlin；`jitterBufferTarget = 0`。HTML 元素盖在 Compose 画布之上，键鼠监听直接挂在元素上（`KeyboardEvent.code` → HID，换算与桌面相同）；要悬浮在画面上的统计照常画在画布上，用 `clip-path` 在元素上留出同样形状的洞露出来（`BrowserPictureOverlay`）；远端光标形状换成元素的 CSS `cursor`（PNG data URL，上限 128 像素）。延迟统计（`requestVideoFrameCallback` 的 captureTime）未接入，统计里不显示延迟。
- 剪贴板只写（`BrowserClipboard`），图片只能写 PNG，JPEG 经画布转一次：`navigator.clipboard.readText()` 要授权，Firefox、Safari 每读一次都弹确认，不能用于轮询。
- 信令：经服务器 relay（`wss://`）。“局域网地址”只在页面经 `http://`（如本机开发时的 localhost）打开时可用——https 页面不能连 `ws://` 的局域网地址（混合内容），浏览器也不能做 mDNS 发现。
- 密码学：全部用 `@noble`（`@noble/curves` P-256 与 Ed25519、`@noble/hashes` SHA-256 / HMAC / HKDF / Argon2id、`@noble/ciphers` AES-GCM），以 npm 依赖引入。`CryptoProvider` 是同步接口，WebCrypto 只有 Promise，Kotlin/Wasm 在主线程上不能等待，所以不用 WebCrypto（ADR-017）。Argon2id 在主线程同步计算，连接时界面约停顿一秒。
- 浏览器要求：支持 WasmGC（ADR-012）；H.265 是否可用取决于浏览器与硬件，协商不到时用 H.264。
- 字体：Compose for Web 用不了系统字体，遇到自带字体里没有的字会从 `fonts.gstatic.com` 按需下载 Noto 字体分片——国内可能连不上，也是对外请求，个别字（如“允”“畅”）还缺字形。所以 Web 端自带 Noto Sans SC 子集（GB2312 全部字符、常用标点符号与界面文案用到的每个字，常规字重，约 2.3 MB，只放 shared 的 `wasmJsMain/composeResources`，其他平台不带），`WebApp` 先加载字体再显示界面，否则第一帧就会触发在线下载。中等字重的文字按常规显示；罕用字仍会走在线回退。界面文案改动后用 `tools/fonts/subset-noto-sans-sc.py` 重新生成（脚本会列出字体里没有的界面字符）。显示数字的 Geist 子集（docs/01 §9.6）六端都带，只含基本拉丁字符，所以不能用在有中文的文字上，否则 Web 会为缺的字触发在线下载。

## 4. 原生引擎 libgorc_engine

### 4.1 内部结构

```text
native/engine/
├── include/gorc/engine.h   对外唯一 C API
├── exports.map / exports.apple.txt   动态库导出表（只导出 gorc_* 与 JNI_OnLoad）
├── test/               ctest：日志脱敏、数据通道回环、安全存储往返、密码学已知答案、对端连接（5 条通道 + 合成画面视频）
└── src/
    ├── api/            C 入口：参数校验、异常拦截（engine.cpp、secret.cpp、peer.cpp）
    ├── jni/            JNI 胶水（Android、桌面），RegisterNatives 注册到 Kotlin 的 EngineJni、EngineCryptoJni（握手原语）、EngineRtcJni（对端连接与视频）
    ├── transport/      libdatachannel 封装：PeerConnection、预协商 DataChannel、H.264 视频轨（peer.cpp）
    ├── video/          平台无关的视频接口（video_pipeline.hpp：编码帧源、解码渲染器）
    ├── rtp/            接收端排序、NACK 补包与 H.264 组帧、传输层反馈、发送端匀速发送与重传 ✅；H.265、playout-delay 扩展
    ├── cc/             延迟梯度 + 丢包的带宽估计 ✅（纯逻辑，仿真测试）
    ├── video/send/     采集 → 编码 → 打包 → 节奏发送
    ├── video/recv/     组帧 → NACK/PLI → 解码 → 呈现
    ├── platform/       android/ apple/ ohos/ windows/：采集、编解码、渲染、输入注入；B1 起含桌面与鸿蒙的安全存储；
    │                   apple/ 有 macOS 视频与 JAWT 图层，其他平台的视频接口先返回 GORC_ERR_NOT_SUPPORTED
    ├── crypto/         OpenSSL 封装：Ed25519、P-256、HKDF、AES-GCM、Argon2id、随机数
    └── util/           日志回调与地址脱敏、SIGPIPE 处理、单调时钟、线程与无锁队列
```

### 4.2 C API 设计（逐批实现，✅ 为已实现）

约定见 `engine.h` 文件头：纯 C 类型、句柄生命周期、0 成功负数错误、回调不得阻塞。

| 分组 | 函数（草案） | 调用方 |
|---|---|---|
| 生命周期 | `gorc_engine_init(config)`、`gorc_engine_shutdown()`、`gorc_set_log_callback(cb, user, min_level)` ✅、`gorc_engine_api_version()` ✅、`gorc_engine_version()` ✅ | 全部 |
| 诊断 | `gorc_diag_datachannel_loopback(timeout_ms, elapsed_ms)` ✅：127.0.0.1 上两个 PeerConnection 回显一条消息（Spike S1） | 全部 |
| 安全存储 | `gorc_secret_set_directory` / `put` / `get` / `delete` ✅：macOS 钥匙串、Windows DPAPI、Linux 钥匙环、鸿蒙 Asset Store Kit（docs/03 §4.1） | 桌面、鸿蒙 |
| 能力 | `gorc_query_codecs(out[])`（编码/解码 × H.264/H.265 × 硬件/软件）；`gorc_display_list(out, capacity, count)` ✅（显示器 id、桌面位置、像素尺寸、刷新率、缩放、是否主显示器、名称；macOS、Windows） | 全部 |
| 对端连接 | `gorc_peer_create(config, callbacks, user, out)`、`gorc_peer_create_offer`（主控端）、`gorc_peer_create_answer`（被控端）、`gorc_peer_set_remote_answer`、`gorc_peer_add_remote_candidate`（远端描述前到达的候选由引擎暂存）、`gorc_peer_remote_fingerprint`、`gorc_peer_destroy`、`gorc_free` ✅（ADR-023 P1）；回调：本地候选、状态、链路类型（prflx 按已收到的远端候选还原类型）、通道打开/关闭/消息 | 原生端 |
| 数据通道 | 通道规格随 `gorc_peer_create` 一次给全（预协商，两端各自建好）；`gorc_channel_send(peer, id, data, len, binary)`、`gorc_channel_buffered_amount` ✅ | 原生端 |
| 视频发送 | `gorc_video_sender_start(peer, config)`（主显示器或合成测试画面）、`gorc_video_sender_stop`、`gorc_video_sender_request_keyframe`、`gorc_screen_capture_permission` ✅（macOS，ADR-023 P2；Windows，P4）；`gorc_video_sender_set_target(peer, max_long_side, fps, kbps)`（推流中调整，≤ 0 保持不变；以长边上限而非宽高表达，显示器分辨率变化时引擎按原宽高比重新适配）、`gorc_video_sender_get_state(peer, out)`（显示器原始尺寸与刷新率、当前编码参数）✅（画质档位，docs/04 §3.6）；`gorc_video_sender_select_display(peer, id)` ✅（推流中换显示器，docs/04 §7） | 被控端 |
| 视频接收 | `gorc_video_receiver_start(peer, render_target)`（已开始时只更换渲染目标；NULL 只解码）、`gorc_video_receiver_stop` ✅（macOS CALayer*，ADR-023 P2；Windows HWND，P4）；其他平台的 ANativeWindow* / OHNativeWindow*、`gorc_video_receiver_set_scale_mode` | 主控端 |
| 统计与估计 | `gorc_video_get_stats(peer, out)`（帧计数与尺寸）✅、回调 `on_path_changed(path)` ✅；`gorc_peer_get_network(peer, out)` ✅（被控端：可用带宽、往返、丢包率，约每 200 ms 读一次） | 全部 |
| 输入注入 | `gorc_input_permission(request)`、`gorc_input_pointer(x, y, buttons)`（按钮位图与上次比较，变化的发按下/抬起，按住时移动即拖动）、`gorc_input_wheel(dx, dy)`、`gorc_input_key(usage, pressed, modifiers)`、`gorc_input_text(utf8)`、`gorc_input_reset()` ✅（macOS CGEvent，ADR-023 P3；Windows SendInput，P4；其他平台返回 `GORC_ERR_NOT_SUPPORTED`）；`gorc_input_set_display(id)` ✅（坐标映射到所看的显示器）；`gorc_keyboard_grab(enable)` | 被控端（桌面） |
| 密码学 | `gorc_random` ✅、`gorc_sha256` ✅、`gorc_ed25519_generate/public_key/sign/verify` ✅（B2，RFC 8032 已知答案测试）；`gorc_hmac_sha256` ✅、`gorc_hkdf_sha256` ✅、`gorc_aes_gcm_seal/open` ✅（认证失败返回 `GORC_ERR_AUTH_FAILED`）、`gorc_argon2id` ✅、`gorc_p256_scalar_reduce/scalar_random/mul_base/mul/add/sub/point_check` ✅（B3，RFC 4231/5869/9383、GCM 规范与 Argon2id 已知答案测试；SPAKE2+ 流程在 core:crypto 里用这些原语编排） | 原生端 `CryptoProvider`、`IdentityKeyStore` |

### 4.3 线程模型

| 线程 | 职责 |
|---|---|
| 网络线程（libdatachannel） | ICE、DTLS、SCTP、RTP 收发 |
| Pacer 线程 | 按估计带宽匀速发送 RTP，5 ms 粒度 |
| 采集线程 | 系统采集回调，变化检测，送编码器 |
| 编码回调线程 | 取码流、打包、入 Pacer 队列 |
| 接收/解码线程 | 组帧、解码、呈现；不等待、不排队，过期帧直接丢弃 |
| 回调派发线程 | 把事件回调给 Kotlin（JNI AttachCurrentThread 一次后常驻） |

### 4.4 构建与交付

`native/CMakeLists.txt` 统一构建（CMake ≥ 3.25）；`tools/native/build.sh <平台>`（Windows 为 `build-windows.ps1`）先编 OpenSSL、再编引擎，产物汇集到 `native/out/<平台>/lib/`，详见 `native/README.md`。

| 平台 | 交付形式 | 进入安装包的方式 |
|---|---|---|
| Android | `libgorc_engine.so`（arm64-v8a、x86_64，含 JNI） | androidApp 的 `collect<变体>GorcEngine` 任务按 ABI 加入 jniLibs；调试包缺少时告警，发布包缺少时失败 |
| iOS | 合并了全部依赖的 `libgorc_engine.a` | core:engine 按目标生成 cinterop `.def`，静态库嵌入 klib，随静态 `Shared.framework` 进入 App |
| 鸿蒙 | `libgorc_engine.so` | cinterop `.def` 的 `linkerOpts` 让 `libkn.so` 动态依赖它；`publish*BinariesToHarmonyApp` 把它复制到 `entry/libs/arm64-v8a` |
| Windows / macOS | `gorc_engine.dll` / `libgorc_engine.dylib`（含 JNI） | desktopApp 的应用资源目录（`windows-x64/`、`macos-arm64/`、`macos-x64/`），运行时经 `compose.application.resources.dir` 加载 |

Kotlin 侧入口是 `core:engine` 的 `Engines.load()`：校验 C API 版本、把引擎日志接到 `core:log`；Web 返回 null。CI 在 macOS 与 Windows 上编译引擎并运行 ctest 与 jvmTest，Android 在 ubuntu 上编译并打包；鸿蒙需要 DevEco Studio，只在本机验证。

## 5. 网络连接

### 5.1 链路类型判定

| 选中候选对 | `ConnectionPath` |
|---|---|
| 双方均为 host 候选（含 IPv6 本机地址、mDNS `.local` 地址） | LAN_DIRECT |
| 任一方为 srflx / prflx，且都不是 relay | P2P |
| 任一方为 relay | RELAY |

选中的候选是 prflx（对端反射）时先还原真实类型（原生引擎与浏览器规则相同）：同一方已知候选里地址与端口都对上的为准；对不上但来自私有地址、端口与这一方某个主机候选相同的，按主机候选算。后一条针对浏览器：没有摄像头、麦克风授权时只公布默认路由网卡上的主机候选（或用 mDNS 主机名隐藏地址），实际却用同一个套接字从局域网的另一个地址发出。被控端按链路类型假定网络、选画质目标（docs/04 §3.6），判错会让局域网只跑 P2P 的画质。

### 5.2 ICE 策略

- 默认 `iceTransportPolicy = all`，同时收集 host、srflx、relay 候选，Trickle ICE（候选经 Sealed 消息逐条发送）。
- 优先 IPv6：IPv6 普及后大多数家庭宽带可直接互通，绕过 NAT。
- TURN 至少提供 UDP 3478、TCP 3478、TLS 5349（或 443）三种，覆盖封锁 UDP 的办公网络。目前只有 Web 端能用后两种：原生端的 libjuice 只支持 UDP 中继。
- “强制中继”模式使用 `relay` 策略，两端任一方打开都有效：
  - 只公布中继候选，也只与同一台中继服务器上的对方候选通信，其余（包括夹在 SDP 里的）一律不用。libdatachannel 的 relay 策略只管前一半：libjuice 仍会从本机套接字直接向对方的每个候选发检查，对方收到就知道了我们的地址，所以由引擎先筛一遍（`transport/relay_only.hpp`）。浏览器自己会做到。
  - 不看候选自称的类型就相信：对方可以把自己的地址说成中继，所以还要与本机分到的中继地址同一个 IP。两端因此要用同一台中继，由同一个信令服务器下发时总是满足；自己填写中继时，两端要填同一台。
  - 不试直连（ADR-033）、不走局域网直连，也不在局域网里发布本机。
  - 信令服务器与中继服务器仍然看得到本机地址；对方与中继服务器在同一个公网 IP 后面时不保证隐藏得住。
- 走中继时继续试直连（ADR-033）：连上后 3、10、30、60 秒各试一次，之后每 5 分钟一次；通了就换过去，界面链路标识随之变化，画面与输入不中断。原生引擎的 ICE 在第一条路通了约 2 秒后就选定、不再检查别的候选，所以由会话层另建一条不带 TURN 的连接来试，不是 ICE 自己切换。
- 连接中断：在同一加密会话里重建整条 WebRTC 连接（ADR-025，libdatachannel 不支持 ICE restart），最多 5 次，间隔 1/2/4/8/8 秒，每次 10 秒内建不起来算失败；“断开”状态先等 3 秒看能否自行恢复。被控端 30 秒等不到新的 offer 则结束会话。

### 5.3 NAT 打洞

依赖 ICE 连通性检查：完全锥形、受限锥形、端口受限锥形 NAT 可以打通；双方都是对称 NAT 时通常失败，走中继。诊断页显示本机 NAT 类型（用两个 STUN 服务器比较映射地址）。后续可评估端口预测以提高对称 NAT 成功率。

### 5.4 局域网直连

- 被控端在 `21900/tcp`（被占用时由系统分配）监听直连信令 WebSocket `ws://<ip>:21900/v1/lan`，并通过 mDNS 发布 `_gorc._tcp`（TXT 字段见 docs/03 §10）。
- 主控端从首页或设备页的局域网设备列表选择、手动输入 `IP[:端口]`、或粘贴对方复制的连接信息，直接在该 WebSocket 上交换 `PeerMessage`，握手、加密与经服务器时完全相同。连上之后 WebRTC 用双方的主机候选直连，链路标识为“局域网”。
- WebSocket 本身不加 TLS：其上传输的只有可公开的 SPAKE2+ 消息与已加密的 Sealed 消息。
- “仅局域网”模式：不连接信令服务器（首页不显示设备码，改显示本机局域网地址），局域网发现与直连照常；没有 STUN/TURN，只能连同一网段的设备。
- 实现（ADR-024，桌面先行）：
  - core:signal 的 `LanNetwork`（jvm 实现 `JvmLanNetwork`）：Ktor CIO 承载 `/v1/lan`，在连接进来时检查来源地址与频率；JmDNS 在每块局域网网卡上各开一个实例发布本机，每 30 秒复查网卡（换 Wi-Fi、插拔网线）。浏览由 `MdnsBrowser` 自己做（ADR-029）：在 5353 端口每 10 秒组播查询一次（刚开始隔 1、2、4 秒），不带已知答案，对方每次都给出完整记录；35 秒没有应答算离开，收到下线通知立即移除。iOS（`NSNetService`）与鸿蒙（`mdns.addLocalService`，经 ArkTS 平台桥）只发布一条“不能被控”的记录（ADR-030），不监听；iOS 挂起后系统会收回发布，回到前台时重新发布。首选地址取默认路由所在网卡，没有时取第一块局域网网卡。
  - core:session 的 `LanPeerTransport` 把局域网连接适配为 `PeerTransport`：被控端收到连接先发 `lan-hello`，主控端 `open()` 建连并读出 `lan-hello`；`MultiPeerTransport` 把服务器 relay 与局域网合成一个 `PeerHub`，被控端的 `ControlledEndpoint`（忙碌状态、锁定）对两条路径共用。
  - 其他平台 `platformLanNetwork()` 返回 null：只能经服务器连接（B8 补主控端的系统 DNS-SD 实现）。

### 5.5 TURN 中继

标准 TURN（RFC 8656），自托管推荐 coturn（`deploy/`）。凭据由信令服务按 TURN REST API 签发：`username = <过期时间戳>:<设备码>`，`credential = base64(HMAC-SHA1(secret, username))`，有效期 1 小时。中继只转发 DTLS 密文。

## 6. 会话编排

- 每个会话一个 `SessionController`（core:session），持有独立的 `CoroutineScope`（`SupervisorJob`），会话结束即取消，所有资源随之释放。
- 状态机：`SessionReducer` 是纯函数（已实现并有测试），状态图见 `SessionState` 文档注释。网络回调、用户操作、计时器统一翻译为 `SessionEvent` 送入单一事件通道，按序归约，状态以 `StateFlow` 暴露给界面。
- 副作用在“进入状态”时触发：进入 `Resolving` 发 lookup；进入 `Authenticating` 开始 SPAKE2+；进入 `Negotiating` 创建 `RtcPeer` 并发 offer；进入 `Closed` 关闭 peer、清零会话密钥。
- 超时：各阶段超时见 docs/01 §7.2，统一由控制器计时，到期发 `SetupTimeout`。
- 画质控制器：订阅引擎的带宽估计（每 200 ms），调用 `QualityPolicy.decide`；降级立即生效，升级需估计带宽连续 3 秒超过下一级所需 115% 才执行，避免来回抖动。

### 6.1 信令客户端（core:signal，B2）

跨网络找到对方有两种途径，对上层是同一个接口 `Rendezvous`，由 `SwitchingRendezvous` 切换，同一时间只用一种：自己的信令服务器（`SignalClient`，本节），或用户勾选的公共服务器（`PublicSignalClient`，§6.2）。有自己的服务器时不连公共服务器。

- 入口 `SignalClient`，由 shared 的 `AppServices` 装配：地址取设置里的“信令服务器”，空则用打包者内置的地址（`BuildInfo.DEFAULT_SIGNAL_SERVER`，本项目发布的版本为空）；两者都空或开启“仅局域网”时不连接。设置改动停顿 0.8 秒后才重连，逐字输入地址时不会每个字符都发起连接。设备身份不可用时不连接，首页显示离线。
- 传输：Ktor WebSocket，引擎按平台选择：Android 与桌面 OkHttp、iOS Darwin（NSURLSession）、Web 浏览器 WebSocket、鸿蒙社区版 CIO。TLS 证书由各引擎按系统信任库校验。单元测试用假传输（`SignalTransport`）。
- 状态机（`SignalState`）：`Idle → Connecting → Authenticating → Online`；连接断开进入 `WaitingToReconnect`，按退避重连；不可恢复的失败进入 `Failed`（地址不合规、设备身份不可用、协议版本不支持），修改设置后重新开始。
- 认证按 docs/03 §5.1：签名由 `IdentityKeyStore` 完成，信令客户端不接触私钥。连接 10 秒内建不起来、认证 10 秒内未完成，都按失败处理并重连。
- 保活：在线后按 welcome 下发的 `heartbeatSeconds`（限定在 5–300 秒）发 `ping`；超过 2 个周期没收到任何消息，判定连接已死并重连；服务器发来的 `ping` 回 `pong`。
- 重连退避：第 n 次等待 min(60 s, 1 s × 2^(n−1))，在该值的后半段随机取值且不少于 1 s，避免大量客户端同时重连；连上过一次后计数归零。
- 在线查询 `lookup`：用 `requestId` 关联 `presence`；10 秒内没有回复按“对方不在线”处理（docs/01 §7.2）；连接断开时未完成的查询立即结束。
- 消息转发：`sendRelay` 把 `PeerMessage` 的 JSON 按 UTF-8 编码后转成 base64url（无填充）放进 `relay`；收到的 `relay` 以服务器填写的 `from` 为准，没有 `from` 或无法解析的直接丢弃并记日志；单条消息上限 64 KiB。不认识的消息类型记录后忽略（docs/03 §2）。
- 设备码：按服务器地址记住分配到的设备码（文档 `signal-device-ids`），重连时在 `hello` 中带上；离线时首页仍显示当前服务器上的号码，换服务器不会显示别的服务器分配的号码。
- 页面顶部的状态（docs/01 §8.1）：已连接服务器 / 正在连接服务器… / 未连接服务器（含重连等待、身份不可用）/ 未配置服务器 / 仅局域网模式 / 服务器地址有误。点“远程控制”“仅查看”时先 `lookup`，对方不在线或超时提示“对方不在线，请确认设备码”，未连上服务器时提示无法发起连接。
- 日志只记状态、错误码与设备码，不记服务器地址、消息内容与 payload（docs/05 §6）。

### 6.2 公共服务器牵线（core:signal，ADR-040）

- 清单在 `PublicServers`：牵线用公共 MQTT 服务器（`wss://`），查公网地址用公共 STUN。增减服务器时跑 `PublicServersLiveTest`（手动，见 CLAUDE.md）确认真的能用；同一服务器的备用地址必须通向同一个服务，否则两台设备碰不上。
- `PublicSignalClient` 同时连着用户勾选的每一个牵线服务器，各自重连（退避 2 秒起、120 秒封顶）。MQTT 只实现用得到的几种报文（`Mqtt.kt`：登录、订阅、QoS 0 收发、心跳），30 秒一次心跳，两个周期没有任何回音就重连。
- 找人：向每个连着的服务器发 `find`，1.5 秒、2.5 秒后没有回音再各问一次，8 秒算没找到。先应答的那个服务器之后一直用：会话消息必须按顺序到达，只有同一条连接上有保证；它断了才换别的。
- 消息格式、设备码与主题名的推算见 docs/03 §5.4。Argon2id 推算信箱约几十毫秒，本机的在连接时算一次，对方的在查找时算一次；回信用随机的收信地址，被控端不需要为每个来访者再算。
- STUN：原生端每次连接只用一个，而且库里是随机挑的。`StunSelector` 在连上服务器后把勾选的都量一遍（每 10 分钟重量一次），连接时只交出最快的那个；一个都不通时全部交出。测量借 `RtcEngine` 收集候选完成，不用另写 UDP 收发。浏览器会同时用全部，不需要挑。
- 设备码只由身份公钥决定，不写 `signal-device-ids`；与自建服务器上分到的号码不同，切换途径后首页显示的号码随之变化。

## 7. 服务端

### 7.1 职责

1. 设备登记：验证 Ed25519 签名，为新公钥分配设备码，记录公钥 ↔ 设备码绑定。
2. 在线查询与消息转发：维护设备码 → WebSocket 连接的映射，转发 `relay` 消息（不解析负载）。
3. 签发 TURN 临时凭据。
4. 速率限制与防滥用。

服务端**不参与**认证与加密，被攻破也只能造成拒绝服务，无法冒充设备或解密会话（docs/03 §1）。

### 7.2 接口

| 接口 | 说明 | 状态 |
|---|---|---|
| `GET /healthz` | 健康检查 | ✅ |
| `GET /v1/info` | 服务名、版本、协议版本 | ✅ |
| `WS /v1/signal` | 信令（docs/03 §5）：认证、在线查询、消息转发、心跳、限流 | ✅ B2 |
| `GET /metrics` | Prometheus 指标：连接数、在线数、各类消息、认证失败、限流次数与 JVM 指标 | ✅ B2 |

默认端口 `21880`（环境变量 `GORC_PORT`）；生产环境前置 Nginx/Caddy 提供 TLS，对外 `wss://<域名>/v1/signal`。反向代理必须保留原始 Host 头（认证签名绑定主机名，docs/03 §5.1）；只有在可信反代之后才设置 `GORC_TRUST_PROXY=true`，此时按 `X-Forwarded-For` 第一个地址做每 IP 限流。

`/metrics` 只在内网提供：单独端口 `GORC_METRICS_PORT`（默认 21881），默认只绑定 `127.0.0.1`（`GORC_METRICS_HOST`），不经对外的反向代理；在容器里运行时改绑 `0.0.0.0`，但不要把该端口映射到公网。全部环境变量见 `deploy/README.md`。客户端内置的默认地址来自构建属性 `gorc.defaultSignalServer`（`BuildInfo.DEFAULT_SIGNAL_SERVER`）。

### 7.3 存储

默认内嵌 SQLite（单机自托管零依赖，xerial sqlite-jdbc，WAL 模式），文件路径由 `GORC_DB_PATH` 指定（默认工作目录下 `gorc-signal.db`，镜像中为 `/data/gorc-signal.db`）；PostgreSQL 留待多实例部署（§7.4）时再接入。表：`devices(device_id PK, public_key UNIQUE, platform, app_version, created_at, last_seen_at)`。设备码为 8 位随机主体（首位 1–9）加 Luhn 校验位，撞号重试；同一公钥始终得到同一设备码。不存 IP 历史、不存会话记录；访问日志保留 7 天，日志中的 IP 只保留前两段。

### 7.4 扩展

单实例可支撑约 10 万在线连接（WebSocket 空闲连接内存约 10–20 KB）；B2 实测 1 万连接在 512 MB 堆上限内稳定运行（docs/reports/B2-信令服务与设备身份.md）。超出后多实例部署：按设备码一致性哈希把连接路由到固定实例，跨实例转发用 Redis Pub/Sub。TURN 独立横向扩展，信令按地域下发最近的 TURN。

### 7.5 部署

`deploy/docker-compose.yml`：信令服务 + Caddy + coturn，后两者用 host 网络。安装与更新用 `deploy/gorc-server.sh`，步骤见 `deploy/README.md`。

- 信令端口只绑 `127.0.0.1`，对外只有 Caddy 的 443：直接暴露会绕过 TLS，还能伪造 `X-Forwarded-For` 躲开限流。
- `.env` 是唯一的配置：coturn 的配置由 compose 用同一份变量生成，密钥与域名不会两边不一致。
- 信令与中继共用一个域名；Caddy 申请的证书每 6 小时检查一次，有变化时复制给 coturn 供 `turns:` 使用。
- 也可以不用域名、直接用公网 IP（`install --ip`）：Let's Encrypt 给 IP 签约 6 天的短期证书，由 Caddy 自动续期。中国大陆的云厂商会按域名拦截未备案的访问（SNI 与 Host），用 IP 连接时没有域名可拦。客户端不需要改动：认证签名绑定的主机名就是这个 IP，不带域名的 TLS 连接由 `default_sni` 对上证书。
- 服务端安装包 `GoRC-<版本>-server.tar.gz`（`tools/server/package-server.sh`）带编译好的信令服务与部署文件，镜像在服务器上构建，服务器不需要 JDK 与源码。更新前备份设备登记库，新版本启动失败时退回。

端口汇总：

| 端口 | 协议 | 用途 |
|---|---|---|
| 443 → 21880 | TCP | 信令 wss（经 TLS 反代） |
| 80 | TCP | Caddy 申请证书、跳转到 HTTPS |
| 21881 | TCP | Prometheus 指标（仅内网，不对公网开放） |
| 3478 | UDP/TCP | STUN / TURN |
| 5349 | TCP | TURN over TLS |
| 49160–49999 | UDP | TURN 中继端口段 |
| 21900 | TCP | 被控端局域网直连信令（客户端监听） |

### 7.6 不运营官方服务（ADR-040）

- 项目不提供信令与中继服务器。用户自建时用 `deploy/`；没有服务器的用户自己挑第三方公共服务器牵线（§6.2）。
- 客户端的组合：公共服务器牵线，只走直连；公共服务器牵线 + 自建中继（设置中填写 TURN 地址、用户名、密码，自建 coturn 使用静态长期凭据）；自建信令 + 它下发的中继；自建信令 + 另填的中继。
- 填了自己的中继就只用它，不再用信令下发的（`OwnRelay.kt`），STUN 不受影响。两端不必都填：ICE 只要有一端的中继候选就能连通；但打开“强制中继”时两端要用同一台（§5.2）。
- `gradle.properties` 的 `gorc.defaultSignalServer` 留空；自己打包分发的人可以用它内置地址，内置后不显示公共服务器的提示，也不会连它们。

## 8. 客户端数据存储

| 数据 | 存储位置 | 说明 |
|---|---|---|
| 设备身份私钥 | 平台安全存储（docs/03 §4.1） | 不可导出；Web 为不可导出的 CryptoKey |
| 固定密码验证值（SPAKE2+ w0、L、salt） | 平台安全存储条目 `permanent-password` | 不存明文密码 |
| 设置、最近连接、信任设备 | `<dataDir>/store/<名称>.json`（Web 为 IndexedDB 库 `gorc` 的 `documents` 表） | B1 实现，带版本号便于迁移 |
| 自建中继密码 | 平台安全存储条目 `relay-credential` | 不写进设置 JSON |
| 日志 | `<cacheDir>/logs/gorc.log`，滚动 5 × 2 MB（Web 不写文件） | 不含敏感信息（docs/05 §6） |

实现（`core:storage`）：

- 目录由宿主提供（`AppDirectories`）：Android `filesDir`/`cacheDir`；iOS 沙箱的 Application Support/Caches；鸿蒙应用上下文的 filesDir/cacheDir；Windows `%APPDATA%\GoRC` 与 `%LOCALAPPDATA%\GoRC\Cache`；macOS `~/Library/Application Support/GoRC` 与 `~/Library/Caches/GoRC`；Linux `$XDG_DATA_HOME/GoRC` 与 `$XDG_CACHE_HOME/GoRC`（缺省为 `~/.local/share` 与 `~/.cache`）。
- 文件读写用 kotlinx-io（鸿蒙用社区版）；写入先写 `.tmp` 再原子改名，进程中途被杀时旧内容保持完整。
- 文档格式 `{"version":N,"data":…}`（`VersionedStore`）：旧版本按迁移函数逐级升级；遇到更高版本（用户装回旧版应用）时读默认值且不覆盖；内容损坏时读默认值，原文另存为 `<名称>-corrupt`。
- 本机多开（桌面）：系统属性 `gorc.profile`（或环境变量 `GORC_PROFILE`，1～16 位小写字母或数字）为 `<名称>` 时，目录改为 `GoRC-<名称>`，安全存储条目加 `<名称>.` 前缀（`ProfileSecretStore`），每个实例有独立的设备身份与设备码。用于在一台电脑上同时运行主控端与被控端做联调；macOS 钥匙串的服务名固定，不加前缀时两个实例会共用同一个身份。开发时用 `./gradlew :desktopApp:run -Pgorc.profile=<名称>`。同一台电脑上的 TUN 代理等虚拟网卡会让主机候选互不相通，此时两个实例都加 `-Pgorc.rtc.bindAddress=127.0.0.1`（系统属性 `gorc.rtc.bindAddress` 或环境变量 `GORC_RTC_BIND_ADDRESS`，仅诊断，只用该地址收集主机候选）。打包后的应用用环境变量，例如 `open -n GoRC.app --env GORC_PROFILE=b --env GORC_RTC_BIND_ADDRESS=127.0.0.1`；从应用包启动时 macOS 的“屏幕录制”权限记在 GoRC 名下，从终端启动则记在终端名下——在 Android Studio 的终端里 `./gradlew :desktopApp:run`，权限记在 Android Studio 名下，设置里给 GoRC 开了也不生效；这种开发运行（没有 `jpackage.app-path` 属性）缺权限时，被控提示条会多说明一句。本机打包的 GoRC.app 是临时签名（ad-hoc），macOS 把授权绑在这一次构建的签名哈希上：重新打包后设置里的开关看着还开着，实际已不算数，要在列表里移除 GoRC 再重新添加（或关掉再打开）。
- 安全存储（`SecretStore`）：Android 为 AndroidKeyStore 中不可导出的 AES-256-GCM 包装密钥加密、密文在 `<dataDir>/secrets/`；iOS 为 Keychain（`AfterFirstUnlockThisDeviceOnly`）；Web 为 IndexedDB 中不可导出的 WebCrypto 密钥加密、密文在 `secrets` 表；桌面与鸿蒙经原生引擎实现。Web 端文档也放 IndexedDB 而不是 localStorage，因为不可导出的 CryptoKey 只能存进 IndexedDB，两者放同一个库，清除站点数据时一起消失。

## 9. 鸿蒙构建流程

```bash
# 1. 构建 Kotlin/Compose 共享库并复制到 DevEco 工程
./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp
# 2. 用 DevEco Studio 打开 harmonyApp/，在 Project Structure → Signing Configs 生成调试签名
#    （签名配置写入 build-profile.json5，切勿提交）
# 3. 运行到真机或模拟器；命令行也可：
#    ohpm install --all && node hvigorw.js --mode module -p module=entry@default -p product=default assembleHap
```

- 版本覆盖见 `gradle/ohos-versions.properties`；`-Pgorc.ohos=true` 时只包含 `core:*` 与 `shared`。
- `harmonyApp/entry/oh-package.json5` 中 `@cpf-kmp-cmp/compose` 的版本必须与 `composeMultiplatform` 社区版本一致。
- 已验证（2026-12-15）：本机 `libkn.so` 链接成功，hvigor 可打出未签名 HAP。

## 10. 技术风险与验证项（Spike）

| 编号 | 风险 | 验证方法 | 计划批次 | 失败时的备选 |
|---|---|---|---|---|
| S1 | libdatachannel + OpenSSL 在 OpenHarmony NDK 与 iOS 上的交叉编译 | 五个原生平台各跑通一次数据通道回环（Web 无原生引擎） | B1 ✅：macOS、Windows（CI）、iOS 模拟器、Android 模拟器自动化测试通过，鸿蒙真机“连接自检”通过（docs/reports/B1-工程基础设施.md） | 鸿蒙改用 mbedTLS 后端 |
| S2 | H.265 RTP 与浏览器互通（Chrome、Safari） | 原生被控 → 浏览器主控出画面 | B5 | Web 端固定 H.264 |
| S3 | 原生视频视图嵌入 Compose 且能叠加工具栏（桌面空域、鸿蒙 XComponent） | 各平台做最小 Demo，测叠放与输入事件 | B5/B8（鸿蒙 XComponent 与 Web `<video>` 已嵌入，见 §3.3、§3.6） | 独立置顶工具栏窗口；画面外工具条 |
| S4 | 鸿蒙屏幕采集与输入注入的 API、受限权限申请与上架审核 | 真机验证点击/滑动/按键注入，提交权限申请 | B10+（鸿蒙被控，ADR-021） | 权限审批未完成前先发布仅查看版本 |
| S5 | Windows HEVC 硬件解码不依赖“HEVC 视频扩展” | 直接用 D3D11 Video API 解码 | B5 | 解码端回退 H.264 |
| S6 | Kotlin/Wasm 调用 RTCPeerConnection、`@noble` 的互操作与性能 | Web 端完成一次 SPAKE2+ 与出画面 | B8 ✅（2026-12-18）：`js()` 片段直接调用浏览器与 @noble，无头 Chrome 握手并出 1080p60 画面，不需要另写 JS 模块 | 关键代码改为 JS 模块 |
| S7 | 打洞成功率 | 收集 ≥ 50 组真实网络样本 | B4 | 增加端口预测、部署更多 TURN |
| S8 | 未签名 IPA 重签后，ReplayKit 广播扩展与 App Group 能否正常工作（ADR-022） | 用免费 Apple ID 与付费开发者账号各重签一次，真机启动屏幕广播并出画面 | B9 | 扩展内独立完成会话、不依赖 App Group；或在安装指引中注明被控需要付费账号 |
