# 第三方组件声明

Go远程以 AGPL-3.0-only 发布（见 `LICENSE`）。以下为当前随应用或服务端分发的第三方组件及其许可证；每次发布前按 docs/05 §11 更新。

## 客户端（Kotlin Multiplatform）

| 组件 | 许可证 |
|---|---|
| Kotlin 标准库、kotlinx.coroutines、kotlinx.serialization、kotlinx-datetime（JetBrains） | Apache-2.0 |
| Compose Multiplatform（runtime、foundation、ui、material3、components-resources）、Skiko（JetBrains） | Apache-2.0 |
| AndroidX（activity、core、lifecycle） | Apache-2.0 |
| CPF-KMP-CMP 社区版 Kotlin / Compose 与 `@cpf-kmp-cmp/compose`（仅鸿蒙版） | Apache-2.0 |

## 服务端

| 组件 | 许可证 |
|---|---|
| Ktor（JetBrains） | Apache-2.0 |
| Netty | Apache-2.0 |
| Logback | EPL-1.0 / LGPL-2.1 双许可（本项目按 LGPL-2.1 使用） |

## 原生引擎（B1 接入后生效）

见 `native/third_party/README.md`：libdatachannel、libjuice（MPL-2.0），usrsctp、libsrtp（BSD-3-Clause），OpenSSL（Apache-2.0）。

## 部署

| 组件 | 许可证 |
|---|---|
| coturn（独立进程，以 Docker 镜像使用） | BSD-3-Clause |
