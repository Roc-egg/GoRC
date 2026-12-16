# 架构与产品决策记录（ADR）

每条决策一旦“已采用”，代码与其他文档都以此为准；推翻或修改时新增一条 ADR 并在原条目注明“已被 ADR-xxx 取代”，不要直接改写历史。新增模板见文末。

状态说明：**已采用**（按此开发）、**待确认**（默认按此开发，需要项目负责人最终确认）、**待验证**（依赖技术验证 Spike 的结论）。

截至 2026-12-16，全部 ADR 均为“已采用”。

---

## ADR-001：产品定位为开源、可自托管、端到端加密的跨平台远程控制

- 状态：已采用（2026-12-15）。
- 决策：产品名“Go远程”（英文 GoRC），包名 `com.go.rc`。面向个人与小团队，提供设备码 + 密码即可使用的远程控制；服务端可私有部署；所有画面与输入端到端加密。
- 原因：现有主流产品闭源或强制账号，自托管方案在低延迟与鸿蒙支持上有空白。
- 影响：协议、服务端和安全设计必须公开可审计；不得依赖只有官方服务器才有的能力。

## ADR-002：采用 KMP + Compose Multiplatform 六端共享，鸿蒙使用 CPF-KMP-CMP 社区版

- 状态：已采用。
- 决策：Android、iOS、HarmonyOS、Windows、macOS、Web 共享 Kotlin 领域/协议/会话逻辑与 Compose 界面。桌面为 JVM 目标，Web 为 wasmJs 目标。鸿蒙通过 `-Pgorc.ohos=true` 切换到 CPF-KMP-CMP 社区版 Kotlin（`2.4.21-0.1.0`）与 Compose（`1.12.0-0.1.0`），产出 `libkn.so` 由 `harmonyApp`（DevEco 工程）承载。
- 原因：六端共享界面与业务，减少重复；社区版是目前在鸿蒙上运行 Compose 的可行路线（已在 WinLottery 项目验证）。
- 影响：鸿蒙构建不声明 JVM 与 Wasm 目标；新增 Kotlin 依赖前必须确认社区是否发布了 ohosArm64 构件（docs/05 §11）；鸿蒙产物只能在装有 DevEco 的本机构建。

## ADR-003：数据面在原生引擎（C++），控制面与界面在 Kotlin

- 状态：已采用。
- 决策：屏幕采集、硬件编解码、RTP 打包、拥塞控制、渲染与密码学原语放在 C++17 原生引擎 `libgorc_engine`，对外只暴露 C API；Kotlin 负责界面、信令、握手流程、数据通道协议与画质策略。视频帧永不进入 Kotlin/JVM 堆。
- 原因：逐帧逐包路径对延迟和 GC 极敏感；Windows（D3D11/Media Foundation）、macOS（ScreenCaptureKit/VideoToolbox/Metal）、鸿蒙（OH_AVCodec/XComponent）、Android（AMediaCodec/ANativeWindow）的媒体 API 本身就是 C/C++/ObjC，在原生层可以零拷贝串联。
- 影响：每个平台都要交叉编译引擎；JNI（Android、桌面 JVM）与 cinterop（iOS、鸿蒙）各维护一层薄绑定；Web 端没有原生引擎，媒体走浏览器。

## ADR-004：传输采用 libdatachannel 实现标准 WebRTC

- 状态：已采用（项目负责人 2026-12-15 选定）。
- 决策：原生端使用 libdatachannel（MPL-2.0，计划 v0.25.x）提供 ICE/STUN/TURN、DTLS-SRTP、SCTP 数据通道和 H.264/H.265 RTP 打包；Web 端使用浏览器 RTCPeerConnection。两者都是标准 WebRTC，可以互通。
- 原因：体积小、CMake 构建、C API 可直接 cinterop，六端（含鸿蒙 NDK）都容易编译；接收端可不设抖动缓冲，延迟完全可控。Google libwebrtc 集成成本过高，Rust str0m 会多引入一门语言。
- 影响：拥塞控制与码率自适应需要自研（ADR-005）；FEC、抖动缓冲等 libwebrtc 自带能力按需自建。

## ADR-005：自研拥塞控制——TWCC 反馈 + 延迟梯度/丢包混合估计

- 状态：已采用。
- 决策：发送端为每个 RTP 包加 transport-wide sequence number 扩展；接收端（原生引擎或浏览器）回 RTCP transport-cc 反馈；原生引擎实现 GCC 风格的估计器（趋势线延迟梯度 + 丢包）和发送节奏控制（pacer），输出可用带宽给 Kotlin 画质策略。
- 原因：libdatachannel 不带拥塞控制；TWCC 是浏览器原生支持的反馈格式，Web 主控端不需要额外实现。
- 影响：引擎需要实现 TWCC 头扩展写入与反馈解析、反馈生成（原生接收端）；需要网络损伤仿真测试（docs/04 §12）。

## ADR-006：视频只使用平台硬件 H.265 / H.264，H.265 优先

- 状态：已采用。
- 决策：默认只用平台硬件编解码器；自动模式在双端都有硬件 H.265 时选 H.265，否则 H.264；用户可强制某一格式。不引入 VP8/VP9/AV1 软件编码。
- 原因：硬件编解码是高分辨率高帧率下唯一能同时满足低延迟与低功耗的方案；H.265 在桌面内容上同等画质码率约低 30%–40%。
- 影响：需要逐平台检测硬件能力并上报（`CodecSupport.hardware`）；Windows 上 HEVC 解码不能依赖需另装的系统扩展（Spike S5）。

## ADR-007：身份模型为“设备码 + 访问密码”，账号后续可选

- 状态：已采用（项目负责人 2026-12-15 选定）。
- 决策：每台设备生成 Ed25519 身份密钥，信令服务器分配与公钥绑定的 9 位设备码（含 Luhn 校验位）；连接时输入对方设备码与临时/固定访问密码。V2 再提供可选账号，用于设备列表同步。
- 原因：免注册即可使用，适合自托管；账号不是安全前提，避免账号体系成为攻击面。
- 影响：信任关系存在设备本地；换设备或重置身份后需要重新建立信任。

## ADR-008：端到端加密——SPAKE2+ 认证 + 已认证 SDP 绑定 DTLS 指纹

- 状态：已采用。
- 决策：口令认证使用 SPAKE2+（RFC 9383，P-256/SHA-256/HKDF/HMAC），口令经 Argon2id 派生；被控端只保存验证值。认证得到的会话密钥用于 AES-256-GCM 加密 SDP 与 ICE 候选，DTLS 指纹因此获得认证，DTLS-SRTP 与 SCTP 即构成端到端加密。连接后再比对实际证书指纹，不一致按安全违规中止。
- 原因：信令服务器与中继都无法冒充任一方或解密内容；短口令在 PAKE 下只能在线猜测，可被锁定策略限制。
- 影响：所有平台必须实现相同的 SPAKE2+ 与密钥派生，并用 RFC 测试向量互测；协议细节见 docs/03 §6。

## ADR-009：连接路径为局域网直连 → P2P 打洞 → TURN 中继

- 状态：已采用。
- 决策：ICE 同时收集本机、STUN 反射与 TURN 中继候选，优先直连；中继使用标准 TURN（自托管推荐 coturn），凭据由信令服务按 TURN REST API 临时签发，也支持用户手动配置。提供“仅局域网”（不连接任何服务器，mDNS 发现 + 直连信令）与“强制中继”（隐藏 IP）两种模式。
- 原因：标准 TURN 与浏览器兼容、生态成熟；ICE 自动择优，连接后还能从中继升级到直连。
- 影响：局域网直连需要被控端开放 TCP 21900 的直连信令端口（可配置）。

## ADR-010：信令服务使用 Kotlin/Ktor，与客户端共享协议模块

- 状态：已采用。
- 决策：`server` 模块为 JVM 上的 Ktor 应用，直接依赖 `core:protocol`；部署形态为 Docker 镜像 + coturn。
- 原因：协议类型只定义一次，避免服务端与客户端不一致；团队只需维护 Kotlin。
- 影响：服务端只能使用 JVM 生态；需要横向扩展时按设备码分片（docs/02 §7.4）。

## ADR-011：数据通道预协商，高频数据用定长二进制，低频控制用 JSON

- 状态：已采用。
- 决策：五条固定通道（control/input/pointer/cursor/aux）全部 `negotiated: true` 并使用固定 stream id；指针与光标走不可靠无序通道；输入与光标事件使用小端定长二进制帧（`RealtimeCodec`），控制消息、信令与握手使用 JSON（`ProtocolJson`）。
- 原因：省去 DCEP 往返；最新值语义的数据不应因丢包重传而阻塞；定长二进制最省带宽且易于在 C++/JS 中实现；JSON 便于调试并避免依赖鸿蒙社区尚未发布的 protobuf 构件。
- 影响：二进制布局一经发布只能在末尾追加字段（docs/03 §9.3）。

## ADR-012：最低系统版本

- 状态：已采用（项目负责人 2026-12-15 确认）。
- 决策：

  | 平台 | 最低版本 | 依据 |
  |---|---|---|
  | Android | 8.0（API 26） | NDK `AMediaCodec_createInputSurface` 与 `ANativeWindow_toSurface` |
  | iOS | 15.0 | ReplayKit 广播扩展、VideoToolbox HEVC、Compose 运行要求 |
  | HarmonyOS | 5.0.5（API 17） | CPF-KMP-CMP 要求 |
  | Windows | 10 1809（x64） | Windows.Graphics.Capture、D3D11 视频解码；ARM64 后续评估 |
  | macOS | 13 Ventura | ScreenCaptureKit 完整能力（12.3 引入，13 修正多显示器与光标问题） |
  | 浏览器 | Chrome/Edge 119+、Firefox 120+、Safari 18.2+ | Kotlin/Wasm 需要 WasmGC |

- 影响：低于上述版本的设备不提供安装包。

## ADR-013：鸿蒙被控端支持画面共享与输入注入

- 状态：已采用（项目负责人 2026-12-15 确认系统支持第三方应用注入输入）；**发布时间已被 ADR-021 修改**（推迟到 V1.0 之后）。
- 决策：鸿蒙被控端用 AVScreenCapture 共享画面，并接受远程触控与按键（`DevicePlatform.HARMONY_OS.capabilities.canAcceptInput = true`），与 Android 被控端能力一致。
- 影响：具体注入 API、所需权限（含 ACL 受限权限的申请）与上架审核材料在 B9 落实，由 Spike S4 记录结论；鸿蒙被控端随 V1.0 发布。

## ADR-014：iOS 被控端只做 ReplayKit 画面共享

- 状态：已采用。
- 决策：iOS 不向第三方开放输入注入，被控端通过 ReplayKit Broadcast Upload Extension 共享画面，会话为“仅查看”。
- 影响：广播扩展有约 50 MB 内存上限，扩展内只做编码与发送，不加载 Compose。

## ADR-015：MVP 先打通 Windows / macOS 互控

- 状态：已采用（项目负责人 2026-12-15 选定）。
- 决策：里程碑 M1 交付 Windows ↔ macOS 互控（局域网、P2P、中继、端到端加密、三档画质）；M2 扩展 Android/iOS/鸿蒙/Web 主控端；M3 补齐移动被控端后发布 V1.0。
- 原因：桌面互控是使用频率最高的场景，也能一次验证采集、编码、输入注入的完整链路。
- 影响：批次计划见 docs/06。
- 修改：鸿蒙被控不在 M3 范围，见 ADR-021。

## ADR-016：开源许可证 AGPL-3.0，不上架 App Store

- 状态：已采用（项目负责人 2026-12-15 选定并确认不上架 App Store）。
- 决策：全部源码以 AGPL-3.0-only 发布；第三方依赖必须与 AGPL-3.0 兼容（Apache-2.0、MIT、BSD、MPL-2.0、LGPL 可用；GPL-2.0-only、SSPL、商业闭源不可用）。外部贡献按“入站即出站”原则以 AGPL-3.0-only 授权，不签 CLA，不增加附加许可。
- 原因：App Store 的使用条款与 GPL/AGPL 存在已知冲突；不上架 App Store 就不需要额外的再许可安排。
- 影响：iOS 版不经 App Store（含 TestFlight）分发，提供源码构建与自签安装指引；如将来要上架，需要先取得全部贡献者授权，代价很高，应提前决策。Google Play、华为应用市场等不受此限制。
- 修改：iOS 的具体分发方式见 ADR-022（未签名 IPA）。

## ADR-017：密码学实现——原生端 OpenSSL 3.5 LTS，Web 端 WebCrypto + @noble

- 状态：已采用。
- 决策：原生端统一使用 OpenSSL 3.5 LTS（Ed25519、P-256 点运算、HKDF、AES-GCM、Argon2id、DTLS）；Web 端使用 WebCrypto，缺少的 P-256 点运算与 Argon2id 使用审计过的 `@noble/curves`、`@noble/hashes`。Kotlin 只通过 `CryptoProvider` 调用原语，不自行实现任何密码算法。
- 原因：libdatachannel 的 DTLS 本身就依赖 OpenSSL；3.5 是 LTS 版本（支持到 2030 年）。
- 影响：密钥派生与协议状态机写在 Kotlin common 中，用 RFC 测试向量在六端验证。

## ADR-018：桌面端 JVM + JNI；需要系统权限的功能用原生系统服务

- 状态：已采用。
- 决策：Windows/macOS 客户端是 Compose Desktop（JVM 21，jpackage 打包），引擎经 JNI 加载。无人值守、UAC 提权界面、登录界面采集等需要 SYSTEM/root 权限的能力，由独立的原生服务（Windows Service / macOS LaunchDaemon）承担，GUI 进程通过本地 IPC 控制它（V1.x）。
- 影响：安装包内含 JRE（约 60–80 MB）；系统服务需要单独签名与公证。

## ADR-019：界面中英双语，默认回退中文；文档与注释使用中文

- 状态：已采用（项目负责人 2026-12-15 确认）。
- 决策：界面文案全部放在 Compose 资源中：`values/`（简体中文，作为其他语言的回退）与 `values-en/`（英文）同步维护；Android 原生资源与鸿蒙资源同样以中文为默认、英文放 `values-en` / `en` 限定目录；iOS 开发区域为 `zh-Hans`。中文名“Go远程”，英文名 “GoRC”。仓库文档、代码注释、提交信息使用中文；对外协议字段名、标识符使用英文。
- 原因：主要用户是中文用户；英文环境用户仍能看到英文界面。
- 影响：新增文案必须同时提供中英文；系统语言既非中文也非英文时显示中文。

## ADR-020：运营官方公共信令与中继服务器，同时支持自建

- 状态：已采用（项目负责人 2026-12-15 确认）。
- 决策：
  - 官方运营公共信令服务器与 TURN 中继，客户端默认连接；地址在构建时由 `gradle.properties` 的 `gorc.defaultSignalServer` 注入（`BuildInfo.DEFAULT_SIGNAL_SERVER`），自建分发版可覆盖。
  - 用户可以三种方式组合：全部用官方服务；官方信令 + 自建中继（设置 → 中继服务器）；全部自建（设置 → 信令服务器，`deploy/` 一键部署）。另有不连接任何服务器的“仅局域网”模式。
  - 公共中继公平使用（初始建议值，按运营数据调整）：单个中继会话限速 10 Mbps（coturn `max-bps`，客户端带宽估计自动适应）；同一设备同时只有 1 个被控会话；信令按 docs/03 §5.3 限速。
- 原因：开箱即用需要默认服务器；允许只自建中继，兼顾隐私（中继位置可控）与易用（不必自建信令）。
- 影响：
  - 官方服务器与自建服务器运行同一份 `server` 代码，不得有只在官方服务器上才有的协议能力（ADR-001）。
  - 公共服务器同样只能看到 docs/03 §11 列出的元数据，需公开隐私政策。
  - 在中国大陆运营需完成 ICP 备案等合规手续；依法处理滥用（如电信诈骗）举报，可封禁被举报的设备码（V1.x 增加客户端“拒绝并举报”入口）。
  - 官方服务器域名与部署地域未定（2026-12-16）：`gorc.defaultSignalServer` 暂时留空占位，不填假域名，以免客户端去连一个不存在的地址。留空时客户端没有内置服务器，需要在设置里填写信令服务器；局域网直连不受影响。域名确定后只改这一项。

## ADR-021：鸿蒙被控端推迟到 V1.0 之后

- 状态：已采用（项目负责人 2026-12-16 决定）。修改 ADR-013 的发布时间与 ADR-015 的 M3 范围。
- 决策：
  - V1.0 鸿蒙只做主控端：`DevicePlatform.HARMONY_OS.capabilities` 的 `canShareScreen` 与 `canAcceptInput` 为 false，鸿蒙设备不显示“允许远程控制本机”。
  - 被控端在 V1.0 之后的版本补上，目标仍按 ADR-013：AVScreenCapture 共享画面，接受远程触控与按键，与 Android 被控端一致。
- 原因：项目负责人的排期决定。鸿蒙被控需要申请受限权限并通过上架审核，周期不确定；推迟后不再阻塞 V1.0 发布。
- 影响：
  - Spike S4（注入 API、受限权限、上架审核）随鸿蒙被控移到 B10+。
  - 系统支持输入注入已在 ADR-013 确认，届时不需要重新论证可行性。
  - 协议和共享代码不为此做特殊处理；上线时把两项能力改为 true，并同步 docs/01 §4。

## ADR-022：iOS 以未签名 IPA 发布

- 状态：已采用（项目负责人 2026-12-16 确认）。细化 ADR-016 中的 iOS 分发方式。
- 决策：每个版本在发布页提供未签名 IPA（`CODE_SIGNING_ALLOWED=NO` 构建 Release，再把 `GoRC.app` 放进 `Payload/` 压缩为 `.ipa`），用户用自己的 Apple ID 或开发者证书重签后安装；同时保留从源码构建的说明。
- 原因：不上架 App Store（ADR-016），项目也不持有面向公众的分发证书；未签名 IPA 让用户不装 Xcode 也能安装。
- 影响：
  - 未签名 IPA 不能直接装到 iPhone 上，必须先重签：免费 Apple ID 签出的应用 7 天后失效，需要重签；付费开发者账号签出的有效期为 1 年。安装指引要写清楚这一点。
  - 项目不使用企业证书对外分发（违反 Apple 条款），也不代用户签名。
  - 重签后 ReplayKit 广播扩展与 App Group 能否正常工作由 Spike S8 验证（B9）；重签工具可能改写 Bundle ID，代码不要假设它是 `com.go.rc`（App Group 名称等从签名后的配置读取）。
  - B1 增加打包脚本 `tools/ios/package-unsigned-ipa.sh`，CI 的 macOS 任务产出该构件；2026-12-16 已在本机验证当前工程可以不签名编译 Release。

## ADR-023：先打通主路径，再补校验、压测与优化

- 状态：已采用（项目负责人 2026-12-16 决定）。修改 docs/06 §1 的执行方式。
- 决策：
  - B3 起按主路径推进：发起连接（密码 + SPAKE2+ + 被控端确认 + 加密交换 SDP）→ 看到画面（采集 → 硬件编码 → RTP → 解码 → 渲染）→ 能操作（鼠标键盘）。每一步以“功能在真实应用里走通”为准，单元测试只覆盖协议与密码学的关键正确性（如 RFC 测试向量）。
  - 平台顺序：macOS 先行（开发机可端到端验证），随后 Windows（CI 编译、项目负责人在 Windows 机器上验证），再扩展到其他平台。
  - 主路径打通后集中补齐：B3 安全评审与篡改/重放测试、B4 链路矩阵与 ICE restart、B5 延迟闸门、B6 拥塞控制与网络损伤测试、压测与性能优化。
- 不变的底线：端到端加密、被控端确认与被控浮条从第一版起真实实现，不做绕过它们的临时通道或开关（CLAUDE.md 硬性规则）；安全评审是正式发布前的闸门，只是推迟，不取消。
- 原因：尽早看到完整可用的链路，暴露集成问题；逐批做完整验证会推迟可用版本。
- 影响：docs/06 各批次闸门中的性能、压测与评审项改为“主路径打通后补齐”；验收记录先记录走通情况与已知缺口。

---

## 新增 ADR 模板

```markdown
## ADR-0xx：一句话决策

- 状态：已采用 / 待确认 / 待验证（日期）。
- 决策：做什么，不做什么。
- 原因：为什么这样选，放弃了哪些备选方案。
- 影响：对代码、文档、发布、用户的影响。
```
