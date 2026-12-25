# Go远程（GoRC）

开源、可自托管、端到端加密的跨平台远程控制软件，覆盖 **Android、iOS、HarmonyOS、Windows、macOS、Linux（Ubuntu）和 Web**。

- **低延迟、高画质、高帧率**：平台硬件 H.265 / H.264 编解码，接收端不设抖动缓冲；局域网 1080p60 端到端延迟目标 P95 ≤ 50 ms
- **三档画质**：自动 / 流畅 / 原画，会话中一键切换
- **端到端加密**：SPAKE2+ 口令认证 + 已认证的 DTLS 指纹，信令服务器与中继都无法解密或冒充
- **连得上**：局域网直连 → P2P 打洞 → TURN 中继，自动择优；支持仅局域网、强制中继模式
- **免注册、可自建**：设备码 + 密码即可连接，信任过的设备点一下就能连；默认使用官方公共服务器，也可只自建中继或全部私有部署
- **平台差异**：iOS 被控只能共享画面（系统不开放输入注入）；鸿蒙 V1.0 只做主控端，被控端在后续版本补上；Web 只做主控端。详见 [平台能力矩阵](docs/01-product-design.md#4-平台能力矩阵)

> 当前版本：**[v0.2.0](docs/releases/v0.2.0.md)（2026-12-23）**，可以在 [Releases](https://github.com/Roc-egg/GoRC/releases/latest) 下载。桌面互控、Android 被控与全平台主控已可使用，1.0 之前还要完成安全审计与 iOS 被控，详见 [交付计划](docs/06-delivery-plan.md)。
>
> | | 主控（控制别人） | 被控 |
> |---|---|---|
> | Windows、macOS | ✅ | ✅ |
> | Linux（Ubuntu 22.04 起，v0.2.0 之后的版本） | ✅ | ✅ Wayland 会话第一次要点系统弹窗；没有隐私屏 |
> | Android | ✅ | ✅ 每次连接要在手机上点一次系统的“共享屏幕” |
> | 鸿蒙 | ✅ | 计划在 V1.0 之后 |
> | iOS | ✅ 只在模拟器上验证过 | 计划中，仅共享画面 |
> | Web | ✅ 只用无头浏览器验证过 | 不支持 |
>
> - **怎么连**：目前没有内置公共服务器。同一局域网内用对方首页显示的局域网地址和临时密码连接，对方在确认窗口里勾选“信任此设备”后，以后点一下就能连、不用再输；跨网络要[自建信令服务器](deploy/README.md)，两端填同一个地址。
> - **Web 端**：浏览器不能发现局域网设备；经 HTTPS 打开时也不能直连局域网地址，要用 `wss://` 信令服务器（本机 `http://localhost` 打开时可以直接填局域网地址）；用 `http://<局域网 IP>` 打开时浏览器不提供加密功能，不能连接。
> - **还没做完**：真实弱网与 P2P / 中继链路验证、安全评审、安装包签名与公证。

## 技术栈

| 层 | 技术 |
|---|---|
| 界面与业务 | Kotlin Multiplatform + Compose Multiplatform；鸿蒙使用 [CPF-KMP-CMP](https://gitcode.com/CPF-KMP-CMP/docs) 社区版 |
| 传输 | WebRTC：原生端 [libdatachannel](https://github.com/paullouisageneau/libdatachannel)，Web 端浏览器 RTCPeerConnection |
| 媒体 | 原生引擎（C++17）：系统屏幕采集 + 平台硬件编解码 + 自研 TWCC 拥塞控制 |
| 加密 | SPAKE2+（RFC 9383）、Ed25519、AES-256-GCM、DTLS-SRTP；OpenSSL 3.5 / WebCrypto |
| 服务端 | Kotlin/Ktor 信令服务 + coturn 中继 |

## 文档

| 文档 | 内容 |
|---|---|
| [01 产品设计](docs/01-product-design.md) | 定位、平台能力矩阵、画质模式、流程、页面、非功能需求、版本范围 |
| [02 技术架构](docs/02-architecture.md) | 模块、各平台实现、原生引擎、网络、服务端、技术风险 |
| [03 协议与安全](docs/03-protocol-and-security.md) | 威胁模型、信令、SPAKE2+ 握手、数据通道与二进制帧格式 |
| [04 媒体与延迟](docs/04-media-and-latency.md) | 延迟预算、画质参数、拥塞控制、编码器配置、测试方法 |
| [05 开发规范](docs/05-engineering-standards.md) | 代码、日志隐私、安全编码、测试、发布、Git |
| [06 交付计划](docs/06-delivery-plan.md) | 批次 B0–B10 与里程碑 M1–M3 |
| [07 决策记录](docs/07-decisions.md) | ADR |

## 仓库结构

```text
build-logic/   Gradle 约定插件         core/        共享领域、协议、加密、会话逻辑
shared/        Compose 界面与装配       native/      C++ 原生引擎
androidApp/    Android 宿主            iosApp/      Xcode 工程
harmonyApp/    DevEco 工程             desktopApp/  Windows / macOS / Linux（JVM）
webApp/        Kotlin/Wasm 入口        server/      Ktor 信令服务
deploy/        服务器一键部署          docs/        文档
```

## 构建

环境：JDK 21（Gradle 会按 `gradle/gradle-daemon-jvm.properties` 自动准备）、Android SDK（compileSdk 37）、Xcode（iOS/macOS）、DevEco Studio（鸿蒙）。

先取第三方源码并编译原生引擎（详见 [native/README.md](native/README.md)）：

```bash
git submodule update --init --recursive
tools/native/build.sh host                 # 本机 macOS 或 Linux；其他平台：iossim-arm64、ios-arm64、android-arm64-v8a、android-x86_64、ohos-arm64-v8a
```

```bash
./gradlew jvmTest :server:test             # 共享逻辑与服务端测试
./gradlew :androidApp:installDebug         # Android
./gradlew :desktopApp:run                  # Windows / macOS / Linux 桌面
./gradlew :webApp:wasmJsBrowserDevelopmentRun   # Web（浏览器需支持 WasmGC）
./gradlew :server:run                      # 信令服务，默认端口 21880
open iosApp/iosApp.xcodeproj               # iOS：先复制 Configuration/Local.xcconfig.example 为 Local.xcconfig 并填写团队 ID
```

iOS 不上架 App Store，每个版本发布**未签名 IPA**，需要用自己的 Apple ID 或开发者证书重签后安装（免费 Apple ID 签出的应用 7 天后失效）；见 [ADR-022](docs/07-decisions.md#adr-022ios-以未签名-ipa-发布)。本机打包：`tools/ios/package-unsigned-ipa.sh`。

HarmonyOS：

```bash
tools/native/build.sh ohos-arm64-v8a                                  # 鸿蒙版原生引擎
./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp   # 产出 libkn.so，连同引擎复制到 harmonyApp
# 然后用 DevEco Studio 打开 harmonyApp/，配置签名后运行（签名配置不要提交）
tools/harmony/package-unsigned-hap.sh debug                           # 或者命令行打未签名 HAP
```

Ubuntu（要发布的在 22.04 上打，才能装进 22.04 及以上）：

```bash
tools/linux/install-build-deps.sh          # 编译依赖（JDK 另装）
tools/native/build.sh host && tools/linux/package-deb.sh   # 产物在 build/linux/，用 sudo apt install ./<文件> 安装
```

自托管服务端见 [deploy/README.md](deploy/README.md)。

## 参与贡献与安全

- 贡献指南：[CONTRIBUTING.md](CONTRIBUTING.md)
- 漏洞报告：[SECURITY.md](SECURITY.md)（请勿公开披露）

## 许可证

[AGPL-3.0-only](LICENSE)。第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
