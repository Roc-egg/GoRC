# 开发规范

文档状态：开发基线 v0.1（B0）
更新日期：2026-12-16
适用范围：本仓库全部代码、脚本与文档；违反“必须”条款的改动不得合入。

## 1. 总则

1. **先文档、后开发**：改变产品行为、协议、架构的工作，先更新 docs/01–04 或新增 ADR，再写代码；代码与文档同一个 PR 提交。
2. **注释写原因**：代码注释、KDoc 用中文，说明“为什么这样做”和约束条件，不复述代码在做什么；引用相关文档章节或 ADR 编号。
3. **协议与数据格式是契约**：`core/protocol` 与二进制布局的任何变更遵守 docs/03 §2 的兼容规则。
4. **延迟预算优先**：任何改动不得在 docs/04 §2 的关键路径上增加同步等待。
5. **安全默认**：不得新增绕过端到端加密、被控端确认或被控浮条的开关。

## 2. 仓库与模块

- 模块依赖必须遵守 docs/02 §2 的依赖规则表；新增模块需在该表登记。
- 包名：`com.go.rc.<模块路径>`，例如 `:core:protocol` → `com.go.rc.core.protocol`，界面在 `com.go.rc.ui.<页面>`。约定插件按模块路径自动设置 Android namespace。
- KMP 模块一律使用约定插件 `gorc.kmp.library` / `gorc.kmp.compose`，不在模块里重复声明目标平台。
- 平台相关代码放在对应源集（`androidMain`、`iosMain`、`jvmMain`、`wasmJsMain`、`ohosMain`）；Android 与桌面共享的 JNI 代码放在 B1 建立的 `jvmAndAndroidMain` 中间源集。
- 平台宿主（androidApp、iosApp、harmonyApp、desktopApp、webApp）只做窗口、权限、生命周期与系统能力桥接，不写业务逻辑。
- 生成的代码放在 `build/generated`，不提交。

## 3. Kotlin 编码规范

- 格式：ktlint（`./gradlew spotlessApply`），最大行宽 140；CI 执行 `spotlessCheck`。
- 命名：类型 `UpperCamelCase`；函数、属性 `lowerCamelCase`；常量 `UPPER_SNAKE_CASE`；Composable 函数 `UpperCamelCase`；协议线上名称（`@SerialName`）用小写短横线或下划线，一经发布不可修改。
- 可见性：默认最小可见性；模块对外 API 写 KDoc；`internal` 优先于 `public`。
- 不可变优先：数据类字段用 `val`；集合对外暴露只读类型；状态用 `StateFlow` 暴露。
- 空安全：禁止 `!!`（测试代码除外），用 `requireNotNull` / `checkNotNull` 并写明原因。
- 错误处理：
  - 程序错误（参数非法、状态不可能）用 `require` / `check` 抛异常。
  - 可预期失败（网络、对端拒绝、解析失败）用返回值（可空、密封类结果）表达，不用异常控制流程。
  - 不得吞掉异常；捕获后必须记录日志或转成结果。
  - 协程中不得捕获 `CancellationException` 而不重新抛出。
- 协程：
  - 每个会话一个作用域（docs/02 §6），禁止使用 `GlobalScope`。
  - 不在主线程做 I/O 与密码学运算（Argon2id 必须在 `Dispatchers.Default`）。
  - 引擎回调线程上只做转发（投递到通道），不做耗时工作。
- `expect` / `actual`：优先用接口 + 依赖注入；只有平台工厂、平台常量等无法用接口表达的才用 `expect`。
- 纯逻辑（状态机、画质策略、编解码）写成无 I/O 的纯函数或类，放 commonMain，必须有 commonTest。

## 4. Compose 界面规范

- 文案全部放在 `shared/src/commonMain/composeResources/values/strings.xml`（简体中文，默认与回退语言）与 `values-en/strings.xml`（英文），两份同时修改（ADR-019）；代码中不得出现面向用户的硬编码文案（设备码示例、编码名等专有名词除外）。
- Composable 分为“有状态的页面”与“无状态的组件”：组件只接收数据和回调，不持有业务状态。
- 布局自适应：以 840 dp 为宽屏断点（导航栏切换），页面内容按 `BoxWithConstraints` 适配；不为单一平台写死尺寸。
- 颜色、字号只取 `MaterialTheme`；品牌色定义在 `ui/theme`，新增颜色先更新 docs/01 §9.3。
- 可访问性：图标按钮必须提供 `contentDescription`；可点击区域 ≥ 48 dp；颜色不作为唯一信息载体（链路状态同时有文字）。
- 远程画面区域内不得放置会遮挡画面的常驻元素；工具栏必须可收起。

## 5. 原生 C/C++、Swift 与 ArkTS 规范

**C/C++（native/）**
- C++17；对外只暴露 `engine.h` 中的 C 函数，C++ 类型不得出现在公共头文件。
- 格式：clang-format（Google 风格，缩进 4，行宽 120），B1 加入配置与 CI 检查。
- 编译：`-Wall -Wextra -Wpedantic -Werror`（MSVC `/W4 /WX`）；Debug 构建开启 ASan/UBSan。
- 内存：RAII 管理一切资源；禁止裸 `new`/`delete`；跨 C API 的缓冲区由调用方分配或提供显式释放函数。
- 线程：遵守 docs/02 §4.3 的线程模型；共享状态用无锁队列或明确的互斥，禁止在回调中持锁调用 Kotlin。
- 平台代码放在 `src/platform/<平台>/`，公共代码不得包含平台头文件。

**Swift（iosApp）**、**ArkTS（harmonyApp）**
- 宿主代码保持最小：生命周期转发、权限申请、系统视图创建。
- ArkTS 遵守 DevEco 默认规则（strict 模式）；日志用 `hilog`，域 `0x0000`，标签 `GoRC`。
- NAPI 胶水（`napi_init.cpp`）只做类型转换和线程切换，校验所有参数并以 `napi_throw_*` 报告错误。

## 6. 日志与隐私

日志级别：`ERROR`（需要处理的失败）、`WARN`（可恢复的异常）、`INFO`（会话生命周期关键节点）、`DEBUG`（开发诊断，发布版默认关闭）。

**禁止**写入日志、崩溃报告或任何上报数据的内容：

- 访问密码（含临时密码）、Argon2id 输出、SPAKE2+ 中间值、会话密钥、私钥
- Sealed 消息明文、SDP 全文（只可记录选中的编码与候选类型）、ICE 候选中的完整 IP（记录时脱敏为 `192.168.x.x`）
- 剪贴板、文件名、输入的按键与文本
- 设备身份公钥全文（只记录 §4.1 定义的身份指纹）

允许记录：设备码、会话 ID 前 8 位、状态迁移、错误码、链路类型、码率/帧率/延迟统计。

客户端日志只存本地（docs/02 §8），用户主动“导出诊断日志”时才离开设备，导出前再次脱敏。服务端日志保留不超过 7 天。

### 6.1 日志接口（`core:log`）

- 客户端代码统一用 `Log.d/i/w/e(tag, throwable?) { 消息 }` 或类内的 `Logger(tag)`，不直接用 `println`、`android.util.Log`、`NSLog`。消息写在 lambda 里：级别未开启或没有输出目标时不求值。
- 输出目标由应用装配在启动时 `Log.install(...)` 安装：`ConsoleLogSink`（logcat / 标准错误 / NSLog / hilog / 浏览器控制台）与 core:storage 的滚动日志文件。库模块不得自行安装输出目标。
- `Log.minLevel` 默认 `INFO`；发布版不得默认开启 `DEBUG`。
- 文件与控制台的单行格式由 `LogRecord.formatLine()` 统一：`<UTC 时间> <级别字母> <tag>: <消息>[ | <异常类型>: <异常消息>]`。异常只记录类型与消息，不记录堆栈。
- 鸿蒙经 `OH_LOG_Print` 写 hilog（domain `0x4752`），消息按 `%{public}s` 输出，因此进入日志前必须已脱敏。

### 6.2 脱敏工具（`Redact`）

| 内容 | 用法 | 结果 |
|---|---|---|
| IP 地址 | `Redact.ip(addr)` | IPv4 保留前两段 `192.168.x.x`；IPv6 保留前两组 `2001:db8:x:x`（去掉区域标识）；无法解析时 `[ip]` |
| ICE 候选 | `Redact.iceCandidate(line)` | 连接地址与 `raddr` 按 IP 规则脱敏，mDNS 主机名记为 `[mdns]`，保留协议、端口、`typ`；无法解析时整行记为 `[candidate]` |
| SDP | `Redact.sdpSummary(sdp)` | 只输出 `media=… codecs=… candidates=host:n,…`；对端可控的字段只保留安全字符 |
| 会话 ID | `Redact.sessionId(id)` | 前 8 位 |
| 口令、密钥、DTLS 指纹、明文 | `Redact.secret(x)`、`Redact.fingerprint(x)` | 固定为 `[redacted]` |

原则：解析不了的输入不原样输出，返回占位符。新增可能含敏感信息的日志内容时，先在 `Redact` 中加规则与测试。

## 7. 安全编码

- 密码学原语只能经 `CryptoProvider` 调用（ADR-017）；不得引入其他密码库，不得自行实现算法。
- 随机数只用 `CryptoProvider.randomBytes`；`kotlin.random.Random` 不得用于任何安全相关用途。
- MAC、确认值、口令比较使用常量时间比较。
- 敏感字节数组用完清零；不把敏感数据放进 `String`（不可清零）——临时密码显示给用户除外。
- 对端输入一律视为不可信：长度、范围、枚举值全部校验；解析失败丢弃并计数，超过阈值断开会话。
- 被控端执行权限检查（docs/03 §8），不依赖主控端。
- 新增的外部输入解析器必须同时提交越界/畸形输入测试。

## 8. 测试规范

| 层级 | 要求 | 运行方式 |
|---|---|---|
| 单元测试 | core 模块的纯逻辑必须覆盖；修 bug 先写能复现的测试 | `./gradlew jvmTest`（CI 每次提交） |
| 协议测试 | 消息 JSON 形态、二进制字节布局、前向兼容（未知字段/类型/尾部字节） | 同上 |
| 密码学测试向量 | RFC 9383、RFC 5869 向量 + 项目向量，六端都要跑 | `jvmTest`、`iosSimulatorArm64Test`、`wasmJsTest`、鸿蒙真机测试 |
| 服务端测试 | Ktor `testApplication` | `./gradlew :server:test` |
| 互通测试 | 原生 ↔ 原生、原生 ↔ 浏览器建链与出画面 | B4 起，`tools/interop/` 脚本 |
| 性能测试 | docs/04 §12 的延迟与网络损伤场景 | 每个里程碑前，结果记入 `docs/reports/` |
| 真机验收 | 每个平台的最低版本与最新版本各一台 | 每个里程碑前 |

测试命名：`被测行为描述`的英文驼峰（如 `parseRejectsAdjacentTransposition`），断言失败信息写中文。

## 9. 版本、签名与发布

- 版本号：语义化版本 `MAJOR.MINOR.PATCH`，六端统一；唯一来源是 `gradle/libs.versions.toml` 的 `app-versionName` / `app-versionCode`，`iosApp/Configuration/Config.xcconfig`、`harmonyApp/AppScope/app.json5` 与 `native/CMakeLists.txt`（引擎版本）同步修改，由 `./gradlew checkVersionConsistency` 校验（CI 执行）。
- 协议版本独立于应用版本（docs/03 §2）。
- 安装包文件名 `GoRC-<版本>-<平台>` 与 `SHA256SUMS` 的格式是对外约定：已发布的应用按它们检查、下载更新（ADR-037），`gorc-server update` 也依赖它们，不能改名。
- **签名材料一律不提交**：Android keystore 与 `keystore.properties`、iOS 证书与 `Local.xcconfig`、鸿蒙 `.p12/.p7b/.cer` 与 DevEco 写入 `harmonyApp/build-profile.json5` 的 `signingConfigs`、Windows 代码签名证书、Apple 公证凭据。`.gitignore` 已排除常见文件；提交前用 `git diff harmonyApp/build-profile.json5` 确认签名配置未混入。
- 发布产物：Android APK/AAB、鸿蒙 HAP（DevEco 本机构建）、iOS 未签名 IPA（不上架 App Store，用户自行重签安装，ADR-016/022）、Windows MSI（以后加代码签名）、macOS DMG（固定的自签名证书，以后加公证）、Ubuntu `.deb`（x86_64 与 arm64）、Web 静态文件、服务端安装包（在服务器上构建 Docker 镜像，docs/02 §7.5）。每个发布附带 `SHA256SUMS`、许可证与第三方声明。
- 打包脚本：iOS 未签名 IPA `tools/ios/package-unsigned-ipa.sh`（产物在 `build/ios/`，脚本确认未签名后才打包）；鸿蒙未签名 HAP `tools/harmony/package-unsigned-hap.sh [debug|release]`（产物在 `build/harmony/`，本机 `signingConfigs` 不为空时拒绝构建）；服务端安装包 `tools/server/package-server.sh`（产物在 `build/server/`，文件名是服务器上 `gorc-server update` 查找新版本的依据，不能改）；Ubuntu 安装包 `tools/linux/package-deb.sh`（产物在 `build/linux/`，名为 `GoRC-<版本>-linux-<amd64|arm64>.deb`，在对应架构的 Ubuntu 22.04 上打，CI 用同版本的容器）；Windows 安装包 `tools/windows/package-msi.ps1`（产物在 `build/windows/`）。都附 `.sha256`。
- Windows 安装包的约束：jpackage 生成的安装包在卸载与升级时会删掉整个安装目录，所以安装目录的最后一级必须是 `GoRC`（脚本在模板里强制），否则会连带删掉用户放在那里的文件。安装版靠 `app/installed-by-msi` 这个文件认出自己，免安装版没有它；升级标识 `D6CE87F0-…` 不得修改。文件名从 0.3.1 起为 `GoRC-<版本>-windows-x64-setup.msi`，不能改回没有 `-setup` 的旧名字：0.3.0 的应用内更新从安装目录里的缓存直接安装，旧版卸载时把安装包也删了，结果旧版没了、新版没装上；找不到旧名字它就只打开下载页。`提交检查`会真的安装、升级、卸载各一遍（`tools/windows/test-msi.ps1`，默认目录与自选目录）。
- 联调测试包：`main` 推送触发的“提交检查”中，Windows 作业一通过，`check.yml` 的 `windows-dev-release` 作业就把 Windows 免安装目录转存到固定的预发布 `windows-dev`（每次覆盖，附 `.sha256`；不等耗时的 macOS 作业）。原因是 Actions 构件经 Azure Blob 下载，国内网络常只有几 KB/s，Release 资产走 GitHub 下载 CDN 快两个数量级。它是未签名的联调包，不算正式发布，不走上面的发布清单；只接受本仓库 `main` 推送触发的运行，PR 产物不进入 Release。
- 发布流程（`.github/workflows/release.yml`）：写好 `docs/releases/v<版本>.md`（发布说明，作业里缺了直接失败），推送标签 `v<app-versionName>` 即触发；标签与 `app-versionName` 不一致时失败。并行构建 Android 签名 APK、macOS DMG（Apple 芯片）与 iOS 未签名 IPA、Windows MSI 与免安装 zip、两个架构的 Ubuntu `.deb`、Web 静态文件、服务端安装包，汇总后附 `LICENSE.txt`、`THIRD_PARTY_NOTICES.md`、`SHA256SUMS` 创建 Release。带“-”后缀的版本标为预发布，其余作为“最新版本”。0.1.0 曾按“0.x 一律预发布”处理；0.2.0 起改为正式发布（项目负责人 2026-12-23 决定），因为主要功能已在真机上可用，一直标预发布会让人以为只是测试包。1.0 的条件不变（第三方安全审计、iOS 被控，docs/06 B9），在那之前每份发布说明都要写明还没有做安全审计、安装包未签名公证。鸿蒙 HAP 仍在本机构建。
- Android 发布签名：密钥库（PKCS12，别名 `gorc`）在维护者本机 `~/.gorc-release/`，并存于仓库的 Actions Secrets（`GORC_ANDROID_KEYSTORE_BASE64`、`GORC_ANDROID_KEYSTORE_PASSWORD`、`GORC_ANDROID_KEY_ALIAS`）；以后每个版本都必须用同一把，丢失后已安装的用户无法覆盖升级，务必另行备份。构建脚本依次找环境变量（`GORC_ANDROID_KEYSTORE_FILE` 等，CI 用）、`gorc.android.keystoreProperties` 指向的属性文件（本机写在 `~/.gradle/gradle.properties`）、仓库根目录被忽略的 `keystore.properties`；都没有时发布包不签名。
- macOS 发布签名（ADR-039）：`tools/macos/package-dmg.sh` 打 DMG（产物在 `build/macos/`），用固定的自签名证书签名并核对指纹。证书 `gorc-macos-signing.p12` 与密码 `gorc-macos-signing.password` 在维护者本机 `~/.gorc-release/`，并存于仓库的 Actions Secrets（`GORC_MACOS_SIGNING_P12_BASE64`、`GORC_MACOS_SIGNING_PASSWORD`）；以后每个版本都必须用同一张，丢了就得换，用户更新后要重新允许录屏与辅助功能，务必另行备份。`提交检查`用当场生成的证书走一遍同样的步骤，不用发布证书。
- macOS 本机开发签名：Compose 打出的 GoRC.app 是临时签名，屏幕录制、辅助功能授权在每次重新打包后失效。`~/.gradle/gradle.properties` 设 `gorc.macos.signIdentity`（证书 SHA-1 指纹或完整名称，如 Apple Development 证书）后，`createDistributable` 完成时用它重签，授权跟着证书保留。只用于本机调试，不能拿去发布：证书名里有个人邮箱。
- 发布前检查清单：版本号一致（`checkVersionConsistency`）、`THIRD_PARTY_NOTICES.md` 更新、协议兼容性确认、docs/06 对应里程碑验收记录完成（预发布可以先于验收）、发布说明写好。

## 10. Git 与代码评审

- 分支：维护者直接在 `main` 上开发和推送，不开功能分支（项目负责人 2026-12-16 决定）。`main` 必须始终可构建：推送前在本机跑过与改动相关的检查（见 CLAUDE.md 常用命令），推送后 CI 变红要优先修复。
- 外部贡献者通过 PR 合入（CONTRIBUTING.md），使用 squash 合并。
- 提交信息：中文，一句话说明做了什么及原因，如“画质策略改为降级立即生效、升级需持续富余（docs/04 §3.5）”；涉及 ADR 时注明编号。
- PR 要求（外部贡献）：
  - 说明改动、原因、测试方式；有界面变化附截图。
  - CI 全绿：`spotlessCheck`、`jvmTest`、`:server:test`、Android 构建、Wasm 与 iOS 编译。
  - 协议、密码学、权限相关改动需要至少一位维护者额外审查，并在 PR 标题加 `[安全]`。
- 不提交：构建产物、IDE 配置、签名材料、真实用户数据、包含个人信息的日志。

## 11. 依赖管理

- 所有版本集中在 `gradle/libs.versions.toml`；模块中不得写死版本号。
- **新增 Kotlin 依赖前必须确认**：
  1. 支持全部目标（android、iOS、jvm、wasmJs）；
  2. CPF-KMP-CMP 社区是否发布了 ohosArm64 构件（同步在 `gradle/ohos-versions.properties` 加覆盖版本）；没有时只能放在非 ohos 源集，并说明鸿蒙端的替代方案；
  3. 许可证与 AGPL-3.0 兼容（ADR-016）。
- 新增原生依赖见 `native/third_party/README.md`。
- 依赖升级单独提 PR，说明变更日志中的破坏性改动；Kotlin 与 Compose 升级要同时确认社区鸿蒙版本是否跟进。
- 每次发布前更新 `THIRD_PARTY_NOTICES.md`。

## 12. 文档与 ADR

- 文档目录：`01` 产品设计、`02` 技术架构、`03` 协议与安全、`04` 媒体与延迟、`05` 开发规范（本文）、`06` 交付计划、`07` 决策记录；测试与验收报告放 `docs/reports/`。
- 每份文档顶部注明状态与更新日期；章节编号稳定，代码中可以“docs/03 §6.2”的形式引用。调整章节编号时全局搜索引用一并修改。
- 何时写 ADR：选型、协议、架构边界、安全策略、平台范围、许可证等难以撤销的决定。模板见 docs/07 文末。
- 文档与代码冲突时，以已采用的 ADR 为准，并在同一 PR 中修正另一方。
