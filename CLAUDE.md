# CLAUDE.md

Go远程（GoRC，包名 `com.go.rc`）：开源、端到端加密的六端远程控制（Android / iOS / HarmonyOS / Windows / macOS / Web）。

## 开工前必读

- 先读与任务相关的文档章节：产品 `docs/01`、架构 `docs/02`、协议与安全 `docs/03`、媒体与延迟 `docs/04`、规范 `docs/05`、计划 `docs/06`、ADR `docs/07`。
- 当前批次与范围以 `docs/06-delivery-plan.md` 为准；不做批次范围外的功能。
- 改变产品行为、协议、架构时，先改文档或新增 ADR，再改代码，同一次提交。

## 硬性规则

- 视频帧不进入 Kotlin；数据面在 `native/`（C++），Kotlin 只做控制面（ADR-003）。
- 密码学原语只经 `CryptoProvider` 调用，Kotlin 中不实现任何密码算法（ADR-017）。
- 协议兼容：只能追加字段/类型；`@SerialName` 与二进制布局发布后不可修改（docs/03 §2、§9.3）。
- 模块依赖遵守 docs/02 §2 的依赖规则表。
- 日志不得包含密码、密钥、SDP 全文、完整 IP、剪贴板、按键内容（docs/05 §6）。
- 界面文案放 `shared/src/commonMain/composeResources/values/strings.xml`（中文，默认）与 `values-en/strings.xml`（英文），两份同时改（ADR-019）。
- 不得新增绕过端到端加密、被控端确认、被控浮条的开关。
- 新增 Kotlin 依赖前确认 CPF-KMP-CMP 是否有 ohosArm64 构件，并同步 `gradle/ohos-versions.properties`（docs/05 §11）。
- 签名材料不提交；`harmonyApp/build-profile.json5` 的 `signingConfigs` 必须保持为空。
- 注释、KDoc、文档、提交信息用中文，写“为什么”。

## 常用命令

```bash
./gradlew spotlessApply                                   # 格式化（ktlint）
./gradlew jvmTest :server:test                            # 单元测试
./gradlew :androidApp:assembleDebug :webApp:compileKotlinWasmJs :desktopApp:compileKotlin :shared:compileKotlinIosSimulatorArm64
./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp   # 鸿蒙共享库
cmake -S native -B native/build-host && cmake --build native/build-host  # 原生引擎（cmake 可用 Android SDK 自带的）
```

## 代码地图

- `build-logic/`：约定插件 `gorc.kmp.library`（目标平台、鸿蒙反射声明 ohosArm64）、`gorc.kmp.compose`
- `core/model`：`DeviceId`（Luhn）、`QualityMode`、`CodecNegotiation`、`DevicePlatform.capabilities`、`SessionPermission`
- `core/protocol`：`SignalMessage`、`PeerMessage`/`SealedBody`、`ControlMessage`、`DataChannelSpec`、`realtime/RealtimeCodec`
- `core/crypto`：`CryptoProvider`、`IdentityKeyStore`、`AccessPassword`、`LockoutPolicy`、`SafetyNumber`
- `core/rtc`：`RtcEngine` 等 WebRTC 抽象
- `core/media`：`QualityPolicy`（与 docs/04 §3 的参数和示例表由测试锁定）
- `core/session`：`SessionState`、`SessionReducer`
- `shared`：`App()`、`ui/*` 页面；`iosMain/MainViewController`、`ohosMain/MainArkUIViewController`
- `server`：Ktor 模块 `gorcModule()`
- `native/engine/include/gorc/engine.h`：C API
