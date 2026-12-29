<div align="center">

<img src="design/branding/gorc-icon.svg" width="96" alt="Go远程图标">

# Go远程（GoRC）

开源、可自建、端到端加密的跨平台远程控制

Windows · macOS · Ubuntu · Android · iOS · 鸿蒙 · Web

[![最新版本](https://img.shields.io/github/v/release/Roc-egg/GoRC?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=7650EE)](https://github.com/Roc-egg/GoRC/releases/latest)
[![提交检查](https://github.com/Roc-egg/GoRC/actions/workflows/check.yml/badge.svg?branch=main)](https://github.com/Roc-egg/GoRC/actions/workflows/check.yml)
[![许可证](https://img.shields.io/badge/license-AGPL--3.0--only-3054F2)](LICENSE)

[下载](#下载) · [快速开始](#快速开始) · [自建服务器](#自建服务器) · [从源码构建](#从源码构建) · [文档](#文档)

</div>

## 特点

- **端到端加密**：画面、键鼠和剪贴板只有两端能解开，服务器和中继都看不到内容。
- **不用注册**：输入设备码或局域网地址，加上临时密码就能连。信任过的设备点一下直接连接。
- **延迟低、画面清晰**：优先用显卡编解码，局域网最高 4K 60 帧，画质随网络自动调整；也可以手动选“流畅”或“原画”。
- **局域网不需要服务器**：同一网络里的设备会自动出现在列表中，直接互连。
- **没有服务器也能跨网络**：从列表里选一个第三方公共服务器牵线，画面仍然只在两台设备之间直接传；不选就不会连。
- **可以完全自建**：跨网络用的信令与中继服务器一条命令装好，没有域名也行。
- **保护被控的电脑**：隐私屏盖住本机屏幕，断开后自动锁屏。

## 下载

到 [Releases](https://github.com/Roc-egg/GoRC/releases/latest) 下载对应的文件，安装时的系统提示怎么处理见发布说明。

| 平台 | 系统要求 | 下载文件名结尾 |
|---|---|---|
| Windows | 10 1809 及以上，x64 | `windows-x64-setup.msi`，免安装版为 `windows-x64.zip` |
| macOS | 13 及以上，Apple 芯片 | `macos-arm64.dmg` |
| Ubuntu | 22.04 及以上 | `linux-amd64.deb`，ARM 设备为 `linux-arm64.deb` |
| Android | 8.0 及以上 | `android.apk` |
| iOS | 15 及以上 | `ios-unsigned.ipa`，要用自己的 Apple ID 或证书重签后安装 |
| Web | Chrome / Edge 119、Firefox 120、Safari 18.2 及以上 | `web.zip`，部署到 HTTPS 网站后使用 |
| 鸿蒙 | — | 暂不提供安装包，需要[自己构建](#从源码构建) |

## 快速开始

本项目**不提供服务器**，按两台设备所在的网络选一种方式：

**在同一局域网**

1. 两台设备都打开 GoRC。
2. 在“常用设备”里点对方；列表里没有时，输入对方首页显示的局域网地址。
3. 输入对方首页显示的临时密码，对方点“接受”。

**不在同一网络**

1. 让两台设备能找到对方，二选一：
   - **借用公共服务器**：在两端的“设置 → 网络 → 公共服务器”里选同一个牵线服务器。它们由第三方免费开放，可能变慢或停用；只用来牵线，两边的网络不允许直连时会连不上。
   - **[自建一台服务器](#自建服务器)**：在两端的“信令服务器”里填同一个地址。它带中继，网络不能直连时也能用。
2. 输入对方首页显示的设备码和临时密码，对方点“接受”。在对方那里点“复制连接信息”发过来，粘贴一次就能填好。

对方接受时勾选“信任此设备”，以后连接就不用再输密码。

> 不要把设备码和临时密码告诉陌生人。自称客服、公检法或银行人员来要的，都是诈骗。

## 平台支持

| 平台 | 控制别人 | 被查看 | 被操作 | 说明 |
|---|:-:|:-:|:-:|---|
| Windows | ✅ | ✅ | ✅ | |
| macOS | ✅ | ✅ | ✅ | 需要“录屏”和“辅助功能”权限 |
| Ubuntu | ✅ | ✅ | ✅ | 默认的 Wayland 会话要点系统弹窗：24.04 只需第一次，22.04 每次都要；没有隐私屏 |
| Android | ✅ | ✅ | ✅ | 需要开启无障碍服务；每次都要在手机上允许“共享屏幕” |
| iOS | ✅ | ✅ | — | 系统不允许应用接受远程操作 |
| 鸿蒙 | ✅ | ✅ | 计划中 | 每次都要在手机上允许共享屏幕 |
| Web | ✅ | — | — | 不能发现局域网设备；用 HTTPS 打开时要经公共服务器或自建服务器连接 |

更细的对照见[平台能力矩阵](docs/01-product-design.md#4-平台能力矩阵)。

## 自建服务器

准备一台有公网 IP 的 Ubuntu 22.04+ 或 Debian 12+ 服务器（1 核 1 GB 起），放行[安装指南](deploy/README.md)里列出的端口，然后运行：

```bash
curl -fsSLO https://raw.githubusercontent.com/Roc-egg/GoRC/main/deploy/gorc-server.sh
sudo bash gorc-server.sh install --domain gorc.example.com   # 没有域名时改用 install --ip
```

脚本会装好信令与中继，并自动申请 HTTPS 证书。以后用 `sudo gorc-server update` 更新。

## 当前状态

主要功能已经可用，但还没到 1.0，请先了解这些限制：

- **还没有做第三方安全审计。** 安装包也没有 Windows 代码签名和 macOS 公证，安装时系统会提示来源未知。
- **部分组合还没有在真机上验证完**：Ubuntu 只在虚拟机里测试过，iPhone 与鸿蒙的画面共享、跨网络打洞与中继也还在验证。

各项功能的验证情况和后续计划见[交付计划](docs/06-delivery-plan.md)。

## 从源码构建

需要 JDK 21。按目标平台另外准备：Android SDK 与 NDK r28（Android）、Xcode（macOS、iOS）、DevEco Studio（鸿蒙）。

```bash
git clone --recursive https://github.com/Roc-egg/GoRC.git && cd GoRC
tools/native/build.sh host        # 编译本机的原生引擎（macOS、Linux）；Windows 用 tools/native/build-windows.ps1
./gradlew :desktopApp:run         # 运行桌面端
```

<details>
<summary><b>其他平台、打包与测试</b></summary>

<br>

原生引擎的依赖与全部目标平台见 [native/README.md](native/README.md)。

**Android**

```bash
tools/native/build.sh android-arm64-v8a android-x86_64
./gradlew :androidApp:installDebug
```

**iOS**：先把 `iosApp/Configuration/Local.xcconfig.example` 复制为 `Local.xcconfig` 并填写团队 ID。

```bash
tools/native/build.sh ios-arm64 iossim-arm64
open iosApp/iosApp.xcodeproj
tools/ios/package-unsigned-ipa.sh          # 打未签名 IPA
```

iOS 版不上架 App Store。用免费 Apple ID 重签的应用 7 天后失效，原因见 [ADR-022](docs/07-decisions.md#adr-022ios-以未签名-ipa-发布)。

**鸿蒙**

```bash
tools/native/build.sh ohos-arm64-v8a
./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp
# 用 DevEco Studio 打开 harmonyApp/，配置签名后运行（签名配置不要提交）
tools/harmony/package-unsigned-hap.sh debug   # 或者用命令行打未签名 HAP
```

**Ubuntu 安装包**：要在 22.04 上打，才能装进 22.04 及以上的系统。

```bash
tools/linux/install-build-deps.sh          # 编译依赖，JDK 另装
tools/native/build.sh host && tools/linux/package-deb.sh
```

**Web 与服务端**

```bash
./gradlew :webApp:wasmJsBrowserDevelopmentRun
./gradlew :server:run                      # 信令服务，默认端口 21880
```

**测试**

```bash
./gradlew jvmTest :server:test
```

</details>

## 技术栈

| 部分 | 技术 |
|---|---|
| 界面与业务 | Kotlin Multiplatform + Compose Multiplatform；鸿蒙使用 [CPF-KMP-CMP](https://gitcode.com/CPF-KMP-CMP/docs) 社区版 |
| 原生引擎 | C++17：屏幕采集、H.264 编解码（优先用显卡，没有时用软件）、丢包恢复与带宽自适应 |
| 传输 | WebRTC：原生端用 [libdatachannel](https://github.com/paullouisageneau/libdatachannel)，Web 端用浏览器自带的实现 |
| 加密 | SPAKE2+（RFC 9383）、Ed25519、AES-256-GCM、DTLS-SRTP；原生端用 OpenSSL 3.5，Web 端用 [@noble](https://paulmillr.com/noble/) |
| 服务端 | Kotlin / Ktor 信令服务 + coturn 中继 |

<details>
<summary><b>仓库结构</b></summary>

<br>

```text
shared/        Compose 界面与装配       core/        共享的领域、协议、加密、会话逻辑
native/        C++ 原生引擎             server/      Ktor 信令服务
androidApp/    Android 宿主            iosApp/      Xcode 工程
harmonyApp/    DevEco 工程             desktopApp/  Windows / macOS / Linux
webApp/        Kotlin/Wasm 入口        deploy/      服务器一键部署
build-logic/   Gradle 约定插件         tools/       构建与打包脚本
docs/          文档                    design/      图标与品牌素材
```

</details>

## 文档

| 文档 | 内容 |
|---|---|
| [服务器安装指南](deploy/README.md) | 安装、更新、日常维护、常见问题 |
| [01 产品设计](docs/01-product-design.md) | 定位、平台能力、画质模式、页面与流程 |
| [02 技术架构](docs/02-architecture.md) | 模块、各平台实现、原生引擎、网络、服务端 |
| [03 协议与安全](docs/03-protocol-and-security.md) | 威胁模型、握手、数据通道与二进制格式 |
| [04 媒体与延迟](docs/04-media-and-latency.md) | 延迟预算、画质参数、拥塞控制、测试方法 |
| [05 开发规范](docs/05-engineering-standards.md) | 代码、日志隐私、测试、发布 |
| [06 交付计划](docs/06-delivery-plan.md) | 批次、里程碑、各功能的验证情况 |
| [07 决策记录](docs/07-decisions.md) | 重要技术决策与原因 |

## 参与贡献

欢迎提交 Issue 和 PR，开始前请读[贡献指南](CONTRIBUTING.md)。发现安全漏洞请按[安全政策](SECURITY.md)私下报告，不要公开披露。

## 许可证

[AGPL-3.0-only](LICENSE)，第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
