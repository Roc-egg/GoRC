# Go远程原生引擎 libgorc_engine（ADR-003、ADR-004，docs/02-architecture.md §4）。
#
# 负责全部逐帧/逐包的数据面：WebRTC 传输（libdatachannel）、RTP 扩展与拥塞控制、屏幕采集、
# 平台硬件编解码与渲染、密码学原语（OpenSSL 3.5 LTS）。对外只暴露 include/gorc/engine.h 的 C API，
# Android / 桌面 JVM 经 JNI、iOS / HarmonyOS 经 Kotlin cinterop 调用。
cmake_minimum_required(VERSION 3.22)
project(gorc_engine VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# B3 批次接入：third_party/libdatachannel（git submodule，固定到发布标签）与 OpenSSL 3.5 LTS。
option(GORC_WITH_LIBDATACHANNEL "链接 libdatachannel 提供 WebRTC 传输" OFF)
option(GORC_BUILD_SHARED "构建动态库（JNI 与鸿蒙使用）；关闭时构建静态库（iOS 使用）" ON)

if(GORC_BUILD_SHARED)
    add_library(gorc_engine SHARED)
else()
    add_library(gorc_engine STATIC)
endif()

target_sources(gorc_engine PRIVATE engine/src/engine.cpp)
target_include_directories(gorc_engine PUBLIC engine/include)
target_compile_definitions(gorc_engine PRIVATE GORC_ENGINE_BUILDING=1
                           GORC_ENGINE_VERSION_STRING="${PROJECT_VERSION}")

if(MSVC)
    target_compile_options(gorc_engine PRIVATE /W4 /WX /utf-8)
else()
    target_compile_options(gorc_engine PRIVATE -Wall -Wextra -Wpedantic -Werror)
endif()

if(GORC_WITH_LIBDATACHANNEL)
    message(FATAL_ERROR "libdatachannel 尚未接入，见 native/third_party/README.md")
endif()
