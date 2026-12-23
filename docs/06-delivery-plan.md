# 交付计划与里程碑

文档状态：开发基线 v0.1（B0）
更新日期：2026-12-22
依据：ADR-015（MVP 先打通 Windows/macOS 互控）

## 1. 执行原则

```text
输入条件满足 → 实现批次范围 → 自动化测试 + 目标平台验证 → 验收记录（docs/reports/） → 通过闸门进入下一批
```

- 风险优先：每批先做该批的 Spike（docs/02 §10），Spike 失败立即按备选方案更新 ADR，再继续。
- 每批结束时 `main` 可构建、可演示；未完成的功能用设置开关隐藏，不留半成品入口。
- 安全相关批次（B2、B3）的闸门不得因进度降低。

### 1.1 当前推进方式（ADR-023，2026-12-16 起）

先打通主路径，再补校验、压测与优化：

| 阶段 | 目标（在真实应用里走通） | 对应批次的核心部分 |
|---|---|---|
| P1 连接 | 主控端输入设备码与临时密码 → SPAKE2+ → 被控端确认 → 加密交换 SDP → WebRTC 数据通道建立 | B3、B4 |
| P2 画面 | macOS 被控端采集 → VideoToolbox H.264 → RTP → 主控端解码渲染 | B5 |
| P3 操作 | 鼠标、键盘、滚轮注入（macOS CGEvent） | B7 |
| P4 Windows | 同一路径的 Windows 实现（DXGI / Media Foundation / SendInput） | B5、B7 |
| 补齐 | 安全评审与篡改测试、链路矩阵与 ICE restart、延迟闸门、拥塞控制与画质、网络损伤、压测与优化 | B3–B7 的闸门 |

端到端加密、被控端确认与被控浮条从 P1 起真实实现，不做绕过它们的临时通道。

进展：
- P1–P3：2026-12-17 在 macOS 上走通（同一台电脑双开实例：局域网直连、端到端加密、60 fps H.264 画面、键鼠注入），尚未做跨设备验证。
- P4：Windows 的采集、编解码、呈现与 SendInput 已实现，先用系统自带的同步 Media Foundation 编解码器（docs/02 §3.5）；CI 产出免安装目录 `GoRC-windows-x64`，并转存到预发布 `windows-dev` 供真机下载（docs/05 §9）。2026-12-17 真机验证 Windows 主控 → macOS 被控：画面与键鼠正常；macOS 主控 → Windows 被控待验证。
- 会话控制（主路径之后的第一项）：`gorc-control` 上的 `caps`、`quality`、`video-state`；“自动 / 流畅 / 原画”在会话中切换即生效，带宽估计接入前按链路类型假定网络（docs/04 §3.6）；主控端工具栏“统计”显示编码格式、解码尺寸与帧率、目标帧率与码率。
- 文本剪贴板（桌面）：会话授予 `clipboard` 时经 `gorc-aux` 双向同步会话中新复制的文本（docs/03 §9.4）。
- 局域网直连（ADR-024，B4 的局域网部分提前）：桌面端 mDNS 发现、`/v1/lan` 直连信令、真正不连服务器的“仅局域网”模式，以及连接信息一键复制、粘贴。
- 多显示器切换：被控端列出显示器，主控端工具栏选择要看的那块，画面、键鼠坐标与画质目标一起切换（docs/04 §7）。
- 移动端主控（B8）开始：Android 已能经局域网直连（按地址或 `NsdManager` 发现）控制桌面——AMediaCodec 解码直接输出到 SurfaceView，共享的触屏操作层（触控板 / 直接触控、捏合缩放、软键盘与特殊按键），叠加绘制远端光标；剪贴板文本同步。iOS 同样可用：VideoToolbox + AVSampleBufferDisplayLayer（与 macOS 共用接收代码），`NSNetServiceBrowser` 发现；在模拟器上验证了画面与发现，真机待验证。鸿蒙：OH_VideoDecoder 输出到 ArkTS 构建器里的 XComponent，在真机上验证了画面与触控；局域网发现（`@ohos.net.mdns`，经 ArkTS 平台桥）与剪贴板（只写：对方复制的文本写进本机，读需要受限权限，docs/03 §9.4）2026-12-18 真机验证。Android、iOS 的被控在 B9，在那之前首页不显示“允许远程控制本机”栏。手动联调用 core:session 的 `ManualControlledPeer`（只在测试代码里，固定密码、自动接受、合成画面）。
- Web 主控端（B8，Spike S6 通过）：浏览器 RTCPeerConnection（与原生引擎同样的预协商通道与 recvonly H.264）、`<video>` 画面经 HtmlElementView 嵌入、键鼠与 CSS 远端光标、只写剪贴板；密码学全部用 @noble（同步接口，ADR-017 修订），与原生引擎共用已知答案向量。被控端改为按媒体类型认视频轨（浏览器的 mid 不是 `video`），prflx 候选按 docs/02 §5.1 还原，局域网不再被判成 P2P。2026-12-18 用无头 Chrome 验证：局域网直连与经本机信令服务器 relay 两条路径都能握手并出 1080p60 画面，键鼠、剪贴板正常。Web 端自带 Noto Sans SC 子集，不再从 Google 下载字体（docs/02 §3.6）。真实浏览器（有界面、跨设备）待验证。
- 采集状态告知主控端（2026-12-18）：被控端缺屏幕录制权限等原因没有推流时，经 `capture-state` 告诉主控端，主控端画面区说明原因，不再只给黑屏；开发运行时被控提示条说明权限记在启动它的终端或 IDE 名下（docs/02 §8）。
- 丢包恢复（B5 的 NACK，2026-12-22）：真机上主控端偶发“解码失败，等待关键帧”，查出接收端从不请求重传、把缺包的残帧送去解码、整帧丢失时毫无察觉而一直花屏。改为自己排序、补包、组帧（docs/04 §6），丢包测试进 ctest。真机验证（2026-12-23，macOS 控制手机 28 分钟，Wi-Fi 信道繁忙）：解码 5.1 万帧，没有一次解码失败；补回 2.5 万个包，放弃等待 110 次。
- 带宽自适应（B6，ADR-005，2026-12-22）：传输层反馈、延迟梯度 + 丢包估计、探测、匀速发送、画质控制器防抖（docs/04 §3.5、§4），不再按链路类型固定码率。仿真与本机端到端测试通过，无头 Chrome 作主控端时反馈正常。首次真机测试（2026-12-23）发现繁忙的 Wi-Fi 上估计会误降并困在低速，已修正，同一天第二次真机测试确认不再困住（67 分钟里低于 1.5 Mbps 合计不到 2 秒）；这次又发现 Wi-Fi 停顿时会灌满手机的发送缓冲区、在本机丢包，主控端也会过早放弃补包，已限制未确认的数据量、停顿不计入等待；第三次（鸿蒙控制 macOS）遇到受干扰的 Wi-Fi，估计一步降到底后几分钟回不来，已让停顿期间不再误判、探测不被推迟（docs/04 §4、§6、§12.2）。这三项的真机验证与真实弱网待做；bpp 参数未用实测数据校准。
- Android 被控（B9 提前，ADR-026，2026-12-22）：MediaProjection 画面、无障碍服务注入、局域网被发现与直连、会话浮条。在 API 36 模拟器上用 Web 主控端验证：点按、滚动、拖动、打字、系统导航、旋转、断网重连，以及主控端断开、浮条断开、系统停止共享三种结束方式都会收回共享。同日真机验证：macOS 主控荣耀 Magic8（Android 17），局域网直连，原画 1256×2760，硬件编码，3 分半钟解码 11023 帧（平均约 52 fps），横竖屏切换正常；期间主控端有 4 次“解码失败，等待关键帧”（见上一条，已修）。Windows 主控、后台等待连接、手机互控的触控模式、中文输入未做。
- Android 17 局域网权限（2026-12-22）：补上 `ACCESS_LOCAL_NETWORK` 的声明与申请；v0.1.0 缺少它，在 Android 17 上只能连系统窗口里选过的设备（docs/02 §3.1）。真机验证：发现设备、握手、1080p 画面与远端光标正常（被控端为 `ManualControlledPeer`）。
- 局域网建连重试（2026-12-22）：Android 真机连 macOS 时遇到 ARP 广播连丢三次，系统 2.3 秒就报“主机不可达”，应用只试一次便提示连不上；改为报错时最多试 3 次（docs/03 §10）。
- 断线重连（ADR-025）：媒体连接中断后主控端在同一加密会话里重建连接（最多 5 次，间隔 1/2/4/8/8 秒），被控端不再确认，画质档位与所看的显示器保留。
- 延迟测量（B5 闸门的自动法，docs/04 §12.1）：被控端每帧带 `abs-capture-time`，主控端在解码交给显示时记下延迟，`clock-ping` 每 2 秒对齐时钟；工具栏“统计”显示端到端延迟 P50/P95 与往返。精确法（高速摄像）验收仍按原计划。
- 光标分离：主控端声明自己绘制光标后，被控端不再把光标画进画面，改经 `gorc-cursor` 发位置、经 `gorc-aux` 发形状；桌面主控操控时把本机指针换成远端的形状（docs/04 §7）。

## 2. 里程碑

| 里程碑 | 内容 | 对应批次 |
|---|---|---|
| **M0 工程基线** | 文档、六端空壳、CI | B0 ✅、B1 ✅ |
| **M1 桌面互控 Alpha** | Windows ↔ macOS 互控：局域网 / P2P / 中继、端到端加密、三档画质、键鼠、多显示器、文本剪贴板 | B2–B7 |
| **M2 全平台主控 Beta** | Android、iOS、HarmonyOS、Web 主控端 | B8 |
| **M3 V1.0** | Android 被控、iOS 被控（仅查看）、安全审计、六端发布（鸿蒙被控在 V1.0 之后，ADR-021） | B9 |
| V1.x / V2 | 见 docs/01 §11 | B10+ |

## 3. 批次

### B0 文档与工程基线 ✅（2026-12-15）

- 产物：docs/01–07；KMP 工程（core:model/protocol/crypto/rtc/media/session、shared）；Android/iOS/鸿蒙/桌面/Web 宿主；信令服务骨架；原生引擎 CMake 骨架；部署模板。
- 已实现并有测试：设备码与 Luhn 校验、编码协商、平台能力矩阵、信令/握手/控制消息 JSON、实时二进制帧编解码、临时密码生成与锁定策略、安全码、画质策略、会话状态机、服务端健康检查。
- 已验证：JVM 单测全部通过；Android Debug APK、Wasm、iOS 模拟器、桌面编译通过；鸿蒙 `libkn.so` 链接成功并打出未签名 HAP；iOS 真机 Release 以不签名方式编译并打包为 IPA（2026-12-16，修复了 `Info.plist` 被重复复制导致的 Xcode 编译失败）。
- 闸门：项目负责人确认全部 ADR ✅（2026-12-15）。

### B1 工程基础设施 ✅（2026-12-16，验收记录 docs/reports/B1-工程基础设施.md）

- CI：GitHub Actions 覆盖 spotless、JVM 测试、服务端测试、Android、Wasm、iOS 模拟器测试（macOS runner）；鸿蒙保留本机脚本 `tools/harmony/`。
- iOS 打包：`tools/ios/package-unsigned-ipa.sh` 以 `CODE_SIGNING_ALLOWED=NO` 编译 Release 并打出未签名 IPA，CI 的 macOS 任务上传该构件（ADR-022）。
- 原生引擎：接入 libdatachannel v0.25.x 与 OpenSSL 3.5（git submodule）；六端交叉编译脚本 `tools/native/`；Gradle 打包时拷贝引擎二进制。
- 绑定层：JNI（Android + 桌面共享 `jvmAndAndroidMain`）、cinterop（iOS、ohos），五个原生平台调用 `gorc_engine_api_version()` 成功（Spike S1；Web 没有原生引擎，B4 用浏览器 RTCPeerConnection 验证）。
- 数据层：设置、最近连接的持久化（JSON 文件 / IndexedDB）；平台安全存储接口与实现。
- 日志：统一日志接口与脱敏工具（docs/05 §6）；版本号一致性校验任务。
- 闸门：五个原生平台都能加载引擎并通过一次数据通道回环测试。

### B2 信令服务与设备身份 ✅（2026-12-16，验收记录 docs/reports/B2-信令服务与设备身份.md；官方公共服务部署因域名未定顺延）

- 客户端：Ed25519 身份密钥（`IdentityKeyStore` 六端实现）、信令 WebSocket 客户端（连接、认证、心跳、重连、lookup、relay）。
- 服务端：`/v1/signal` 完整实现、设备码分配（SQLite）、TURN REST 凭据签发、速率限制、Prometheus 指标、Docker 镜像。
- 官方公共服务（ADR-020）：确定域名并写入 `gorc.defaultSignalServer`，部署信令 + coturn（TLS、限速、隐私政策、ICP 备案）。域名未定前该项保持空值，客户端按“没有内置服务器”处理（设置页提示已在 B0 实现）。
- 客户端设置：自建中继的地址、用户名、密码可配置并持久化。
- 首页显示真实设备码与在线状态（按能力隐藏“允许远程控制本机”栏已在 B1 实现）。
- 闸门：两台设备互查在线，relay 消息往返；服务端 1 万模拟连接压测通过。

### B3 端到端加密握手

- `CryptoProvider` 六端实现（原生 OpenSSL / Web WebCrypto + @noble）。
- SPAKE2+、Sealed 消息、identity-proof、锁定策略、临时密码轮换；被控端确认窗口与防诈提醒（docs/01 §8.4）。
- 测试向量：RFC 9383、RFC 5869 + 项目向量，六端全部通过；跨平台握手互测（原生 ↔ 原生、原生 ↔ 浏览器）。
- 闸门：安全评审通过（协议实现走查 + 测试向量 + 篡改/重放/错误密码测试）。

### B4 传输打通

- `RtcEngine` 原生实现（libdatachannel）与 Web 实现（RTCPeerConnection）；五条预协商数据通道；Trickle ICE；链路类型判定与切换；ICE restart。
- 局域网直连：mDNS 发布/发现、`/v1/lan` 直连信令、“仅局域网”模式。
- 打洞成功率采样（Spike S7）。
- 闸门：局域网、P2P、中继三种链路建链成功，DTLS 指纹校验生效；建链时间达到 docs/01 §7.2 目标。

### B5 桌面媒体管线（M1 核心）

- Windows：DXGI 采集、Media Foundation 硬件编码、D3D11 解码与呈现。macOS：ScreenCaptureKit、VideoToolbox、CAMetalLayer。
- RTP H.264/H.265 打包解包、组帧、NACK/RTX、PLI、帧内刷新；`abs-capture-time`、时钟对齐、统计。
- 画面嵌入 Compose 与工具栏叠放方案（Spike S3）；Windows HEVC 解码（Spike S5）；H.265 与浏览器互通预研（Spike S2）。
- 闸门：局域网 1080p60 端到端延迟 P95 ≤ 50 ms（docs/04 §12.1 精确法）。

### B6 拥塞控制与画质档位

- TWCC 扩展与反馈、延迟梯度 + 丢包估计、Pacer、探测。
- 画质控制器（防抖规则 docs/04 §3.5）、会话中切换三档、帧率上限、编码偏好；统计浮层。
- 闸门：docs/04 §12.2 全部网络损伤场景达标；用实测数据校准 bpp 参数并更新文档与测试。

### B7 桌面输入与会话体验 → **M1 桌面互控 Alpha**

- 输入：SendInput / CGEvent 注入、键盘全量转发与钩子、光标分离（形状缓存 + 位置通道）、滚轮高精度、输入法文本。
- 多显示器切换、文本剪贴板同步、权限收回、被控端会话浮条、断线重连体验。
- macOS 权限引导（屏幕录制、辅助功能）；安装包签名与公证。
- 闸门：M1 验收——Windows ↔ macOS 双向互控连续使用 2 小时无阻断问题；docs/01 §10 中延迟、资源、可靠性指标达标。

### B8 移动与 Web 主控端 → **M2 全平台主控 Beta**

- Android（AMediaCodec → SurfaceView）、iOS（AVSampleBufferDisplayLayer）、鸿蒙（OH_VideoDecoder → XComponent，Spike S3）、Web（`<video>` + RTCPeerConnection，Spike S6）。
- 移动端输入：触控板模式、直接触控模式、软键盘、特殊按键菜单、双指缩放平移。
- 局域网发现（各平台 mDNS）。
- 闸门：四个平台都能稳定控制 Windows/macOS，各平台最低版本真机验收。

### B9 移动被控端 → **M3 V1.0**

- Android 被控：前台服务 + MediaProjection + 无障碍注入（主体已提前实现，ADR-026，见 §1.1）；Play 上架的无障碍用途声明。
- iOS 被控（仅查看）：ReplayKit 广播扩展（内存 ≤ 50 MB）；重签后扩展可用性验证（Spike S8）。
- 第三方安全审计与修复；六端发布流水线（iOS 发布未签名 IPA 并附重签安装指引，ADR-022）；用户文档与隐私说明。
- 闸门：审计无未修复高危问题；六端安装包发布。

### B10+ V1.x

鸿蒙被控：AVScreenCapture 共享画面 + 输入注入、受限权限申请与上架审核（ADR-013/021，Spike S4）；文件传输、被控端声音、信任设备（docs/03 §6.4）、无人值守系统服务（ADR-018）、剪贴板图片、静止画面细化、LTR/FEC、码率上限设置。

## 4. 每批交付物清单

- 代码与测试（CI 全绿）
- 文档更新（受影响的 docs/01–05、新增或更新的 ADR）
- 验收记录 `docs/reports/B<n>-<主题>.md`：测试环境、步骤、数据、结论、遗留问题
