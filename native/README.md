# 原生引擎 libgorc_engine

数据面（传输、拥塞控制、采集、编解码、渲染、密码学原语）的 C++17 实现，对外只暴露 `engine/include/gorc/engine.h` 的 C API。设计见 [docs/02-architecture.md §4](../docs/02-architecture.md)。

## 本机构建（桌面）

```bash
cmake -S native -B native/build-host -DCMAKE_BUILD_TYPE=Debug
cmake --build native/build-host
```

## 目标平台

| 平台 | 产物 | 工具链 | 调用方式 |
|---|---|---|---|
| Android | `libgorc_engine.so`（arm64-v8a、x86_64） | NDK r28 + CMake | JNI |
| iOS | `libgorc_engine.a`（arm64、arm64-simulator） | Xcode | Kotlin cinterop |
| HarmonyOS | `libgorc_engine.so`（arm64-v8a） | OpenHarmony NDK（DevEco 自带） | Kotlin cinterop |
| Windows | `gorc_engine.dll`（x64） | MSVC 2022 | JNI |
| macOS | `libgorc_engine.dylib`（arm64、x86_64） | Xcode | JNI |

各平台的交叉编译脚本在 B3 批次放入 `tools/native/`。
