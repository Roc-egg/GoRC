# 原生引擎 libgorc_engine

数据面（传输、拥塞控制、采集、编解码、渲染、密码学原语）的 C++17 实现，对外只暴露 `engine/include/gorc/engine.h` 的 C API。设计见 [docs/02-architecture.md §4](../docs/02-architecture.md)。

## 获取源码

第三方依赖是 git 子模块（[third_party/README.md](third_party/README.md)）：

```bash
git submodule update --init --recursive
```

## 构建

各平台统一用脚本：先编 OpenSSL（按子模块提交号缓存在 `native/build/<平台>/openssl`），再用 CMake 编引擎，产物汇集到 `native/out/<平台>/lib/`。Gradle 打包、cinterop 与 jvmTest 只从 `native/out` 取。

```bash
tools/native/build.sh host                                # 本机 macOS 或 Linux（含 JNI），并运行 ctest
tools/native/build.sh iossim-arm64 ios-arm64              # iOS 模拟器 / 真机静态库
tools/native/build.sh android-arm64-v8a android-x86_64    # Android
tools/native/build.sh ohos-arm64-v8a                      # 鸿蒙（需要 DevEco Studio 或 OHOS_NDK_HOME）
tools/native/build.sh all                                 # 以上全部（不含 host 与 Linux）
tools/native/build.sh --debug host                        # Debug 构建
```

Windows（PowerShell，需要 Visual Studio 2022、Strawberry Perl、CMake、Ninja，可选 NASM）：

```powershell
tools/native/build-windows.ps1
```

Linux（ADR-036）在对应架构的机器上编译，依赖系统的 GStreamer、libsecret 与 X11 开发包；要发布的在 Ubuntu 22.04 上编译：

```bash
tools/linux/install-build-deps.sh                         # 编译与测试依赖；22.04 自带的 CMake 太旧，一并装新的
tools/native/build.sh host                                # 等于 linux-x86_64 或 linux-arm64
```

| 平台目录 | 产物 | 工具链 | 调用方式 | 打包位置 |
|---|---|---|---|---|
| `android-arm64-v8a`、`android-x86_64` | `libgorc_engine.so`（含 JNI，静态 libc++） | NDK r28 | JNI | androidApp 按 ABI 打进 APK |
| `ios-arm64`、`iossim-arm64` | `libgorc_engine.a`（引擎 + libdatachannel + OpenSSL 合并） | Xcode | cinterop（嵌入 klib） | 随静态 `Shared.framework` |
| `ohos-arm64-v8a` | `libgorc_engine.so`（静态 libc++） | DevEco 自带 OpenHarmony NDK | cinterop（`libkn.so` 动态链接） | `harmonyApp/entry/libs/arm64-v8a` |
| `windows-x64` | `gorc_engine.dll`（含 JNI，静态 CRT） | MSVC 2022 | JNI | desktopApp 应用资源 `windows-x64/` |
| `macos-arm64`、`macos-x86_64` | `libgorc_engine.dylib`（含 JNI） | Xcode | JNI | desktopApp 应用资源 `macos-arm64/`、`macos-x64/` |
| `linux-arm64`、`linux-x86_64` | `libgorc_engine.so`（含 JNI，动态链接系统的 GStreamer、libsecret、X11） | GCC 11 | JNI | desktopApp 应用资源 `linux-arm64/`、`linux-x64/` |

要求 CMake 3.25 以上（`add_subdirectory(... SYSTEM)`）：脚本依次查找 `$CMAKE`、PATH、DevEco 自带、Android SDK 中的 CMake。最低系统版本与 ADR-012 一致（macOS 13、iOS 15、Android API 26、Ubuntu 22.04）。

## 约定

- 动态库只导出 `gorc_*` 与 `JNI_OnLoad`（`engine/exports.map`、`engine/exports.apple.txt`），静态链接的 OpenSSL / libdatachannel 符号不外泄，避免与进程里其他 OpenSSL 冲突。
- 引擎自己的代码以 `-Werror`（MSVC `/WX`）编译；第三方代码以 SYSTEM 方式引入，告警不影响构建。
- C++ 异常不穿过 C 边界：`api/` 下的入口统一拦截并返回 `GORC_ERR_INTERNAL`。
- 日志经 `gorc_set_log_callback` 交给 Kotlin 的 `core:log`，离开引擎前 IP 地址已打码（`util/log.cpp`）。
- 首次使用网络时，若 SIGPIPE 仍是默认处理则改为忽略（`util/signals.hpp`，原因见注释）。

## 测试

`tools/native/build.sh host` 与 `build-windows.ps1` 会编译并运行 ctest：

| 测试 | 内容 |
|---|---|
| `redact` | 日志地址打码：真实 IPv4/IPv6 被打码，C++ 名字、时间、版本号、DTLS 指纹不受影响 |
| `loopback` | 经 C API 的数据通道回环（127.0.0.1 上的 ICE、DTLS、SCTP），并检查日志已脱敏 |
| `secret` | 平台安全存储往返（macOS 钥匙串、Windows DPAPI、Linux 钥匙环）；系统存储不可用时记为跳过 |
| `peer` | 经 C API 的两个对端连接（127.0.0.1）：offer/answer、候选暂存、5 条预协商通道双向收发、DTLS 指纹与 SDP 一致、链路类型；macOS 上再用合成画面走 VideoToolbox 编码 → RTP → 组帧 → 解码（不做真实屏幕采集，不触发“屏幕录制”授权） |
| `x11` | 只有 Linux：在单独的虚拟屏幕（Xvfb）上走通真实的屏幕采集、编码、传输、解码、画进窗口，逐个象限核对颜色；换显示器、光标、XTest 键鼠与文字。没装 `xvfb` 时跳过，不会动当前桌面。Wayland 要用户点系统弹窗，没有自动测试 |

各平台在真实运行环境里的加载与回环由 Kotlin 测试覆盖：`:core:engine:jvmTest`（macOS / Windows / Linux）、`:core:engine:iosSimulatorArm64Test`、`androidApp` 的插桩测试（`connectedDebugAndroidTest`）。对端连接经绑定层的收发由 `:core:rtc:jvmTest`（JNI）与 `:core:rtc:iosSimulatorArm64Test`（cinterop）覆盖。
