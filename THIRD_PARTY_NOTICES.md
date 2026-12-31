# 第三方组件声明

Go远程以 AGPL-3.0-only 发布（见 `LICENSE`）。以下为当前随应用或服务端分发的第三方组件及其许可证；每次发布前按 docs/05 §11 更新。

## 客户端（Kotlin Multiplatform）

| 组件 | 许可证 |
|---|---|
| Kotlin 标准库、kotlinx.coroutines、kotlinx.serialization、kotlinx-datetime、kotlinx-io（JetBrains） | Apache-2.0 |
| Compose Multiplatform（runtime、foundation、ui、material3、components-resources）、Skiko（JetBrains） | Apache-2.0 |
| AndroidX（activity、core、lifecycle） | Apache-2.0 |
| CPF-KMP-CMP 社区版 Kotlin / Compose 与 `@cpf-kmp-cmp/compose`（仅鸿蒙版） | Apache-2.0 |
| `@noble/curves`、`@noble/hashes`、`@noble/ciphers`（仅 Web，密码学原语） | MIT |
| Noto Sans SC 子集（仅 Web，界面字体；© 2014-2021 Adobe，保留字体名 “Source”；由 `tools/fonts/subset-noto-sans-sc.py` 生成，字体 name 表内含版权与许可声明） | SIL OFL 1.1 |
| Geist 子集（界面数字；© 2024 The Geist Project Authors；由 `tools/fonts/subset-geist.py` 生成，字体 name 表内含版权与许可声明） | SIL OFL 1.1 |

## 服务端

| 组件 | 许可证 |
|---|---|
| Ktor（JetBrains；桌面另含局域网直连用的 CIO 服务端，ADR-024） | Apache-2.0 |
| JmDNS（仅桌面，局域网发现，ADR-024） | Apache-2.0 |
| SLF4J API（JmDNS 与 Ktor 的日志门面） | MIT |
| Netty | Apache-2.0 |
| Logback | EPL-1.0 / LGPL-2.1 双许可（本项目按 LGPL-2.1 使用） |
| SQLite JDBC（xerial，内含 SQLite 本体） | Apache-2.0（SQLite 为公有领域） |
| Micrometer（core、registry-prometheus） | Apache-2.0 |
| Prometheus Java 客户端（prometheus-metrics-*，Micrometer 依赖） | Apache-2.0 |
| HdrHistogram（Micrometer 依赖） | CC0-1.0 / BSD-2-Clause 双许可 |

## 原生引擎 libgorc_engine

静态链接进 Android、iOS、鸿蒙、Windows、macOS、Linux 客户端（Web 端不含）。版本以 git 子模块固定，见 `native/third_party/README.md`。

| 组件 | 版本 | 许可证 |
|---|---|---|
| libdatachannel | v0.25.0 | MPL-2.0 |
| libjuice（libdatachannel 子模块） | 随 libdatachannel | MPL-2.0 |
| usrsctp（libdatachannel 子模块） | 随 libdatachannel | BSD-3-Clause |
| libsrtp（libdatachannel 子模块） | 随 libdatachannel | BSD-3-Clause |
| plog（libdatachannel 子模块，头文件库） | 随 libdatachannel | MIT |
| OpenSSL | 3.5.10 | Apache-2.0 |
| Opus（libopus） | 1.6.1 | BSD-3-Clause |

MPL-2.0 组件未作修改，源码随本仓库子模块公开。libdatachannel 自带的 nlohmann/json 只用于其示例程序，不编入引擎。

Linux 版动态链接系统自带的 GStreamer、GLib、libsecret（LGPL-2.1-or-later）与 X11 客户端库（MIT），安装包不包含它们，由 apt 从系统软件源安装；编解码插件（其中 x264 为 GPL-2.0-or-later）同样是系统软件包，运行时加载（ADR-036）。

## 部署

| 组件 | 许可证 |
|---|---|
| coturn（独立进程，以 Docker 镜像使用） | BSD-3-Clause |
| Caddy（独立进程，以 Docker 镜像使用） | Apache-2.0 |
