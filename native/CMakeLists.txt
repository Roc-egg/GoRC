# Go远程原生引擎 libgorc_engine（ADR-003、ADR-004，docs/02-architecture.md §4）。
#
# 负责全部逐帧/逐包的数据面：WebRTC 传输（libdatachannel）、RTP 扩展与拥塞控制、屏幕采集、
# 平台硬件编解码与渲染、密码学原语（OpenSSL 3.5 LTS）。对外只暴露 include/gorc/engine.h 的 C API，
# Android / 桌面 JVM 经 JNI、iOS / HarmonyOS 经 Kotlin cinterop 调用。
#
# 各平台的完整构建（含 OpenSSL）用 tools/native/build.sh，见 native/README.md。
# 3.25 起支持 add_subdirectory(... SYSTEM)：第三方头文件的告警不受本项目 -Werror 约束。
cmake_minimum_required(VERSION 3.25)
project(gorc_engine VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(GORC_BUILD_SHARED "构建动态库（JNI 与鸿蒙使用）；关闭时构建静态库（iOS 使用）" ON)
option(GORC_WITH_JNI "编译 JNI 绑定（Android、Windows、macOS）" OFF)
option(GORC_BUILD_TESTS "编译引擎单元测试（只用于主机平台，由 ctest 运行）" OFF)

# ---- libdatachannel（git submodule，固定到发布标签；native/third_party/README.md）----
# 只用 OpenSSL 后端；WebSocket 由 Kotlin 侧的信令客户端负责，不编译。OpenSSL 的位置由调用方通过
# OPENSSL_ROOT_DIR / OPENSSL_INCLUDE_DIR / OPENSSL_SSL_LIBRARY / OPENSSL_CRYPTO_LIBRARY 指定。
set(NO_WEBSOCKET ON CACHE BOOL "" FORCE)
set(NO_EXAMPLES ON CACHE BOOL "" FORCE)
set(NO_TESTS ON CACHE BOOL "" FORCE)
set(USE_GNUTLS OFF CACHE BOOL "" FORCE)
set(USE_MBEDTLS OFF CACHE BOOL "" FORCE)
set(USE_NICE OFF CACHE BOOL "" FORCE)
set(PREFER_SYSTEM_LIB OFF CACHE BOOL "" FORCE)
set(OPENSSL_USE_STATIC_LIBS TRUE)
add_subdirectory(third_party/libdatachannel EXCLUDE_FROM_ALL SYSTEM)

# ---- 引擎 ----
if(GORC_BUILD_SHARED)
    add_library(gorc_engine SHARED)
else()
    add_library(gorc_engine STATIC)
endif()

target_sources(gorc_engine PRIVATE
    engine/src/api/engine.cpp
    engine/src/transport/loopback.cpp
    engine/src/transport/rtc_logging.cpp
    engine/src/util/log.cpp
    engine/src/util/signals.cpp)
target_include_directories(gorc_engine PUBLIC engine/include PRIVATE engine/src)
target_compile_definitions(gorc_engine PRIVATE GORC_ENGINE_BUILDING=1
                           GORC_ENGINE_VERSION_STRING="${PROJECT_VERSION}")
target_link_libraries(gorc_engine PRIVATE LibDataChannel::LibDataChannelStatic)

if(MSVC)
    target_compile_options(gorc_engine PRIVATE /W4 /WX /utf-8)
else()
    target_compile_options(gorc_engine PRIVATE -Wall -Wextra -Wpedantic -Werror)
endif()

if(GORC_WITH_JNI)
    target_sources(gorc_engine PRIVATE engine/src/jni/engine_jni.cpp)
    if(NOT ANDROID)
        # 桌面只需要 JNI 头文件，不链接 libjvm：函数都通过 JNIEnv 函数表调用。
        if(NOT JAVA_HOME)
            set(JAVA_HOME "$ENV{JAVA_HOME}")
        endif()
        if(NOT EXISTS "${JAVA_HOME}/include/jni.h")
            message(FATAL_ERROR "GORC_WITH_JNI 需要 JDK：设置 JAVA_HOME（当前：'${JAVA_HOME}'）")
        endif()
        if(WIN32)
            set(GORC_JNI_PLATFORM_DIR win32)
        elseif(APPLE)
            set(GORC_JNI_PLATFORM_DIR darwin)
        else()
            set(GORC_JNI_PLATFORM_DIR linux)
        endif()
        target_include_directories(gorc_engine SYSTEM PRIVATE
            "${JAVA_HOME}/include" "${JAVA_HOME}/include/${GORC_JNI_PLATFORM_DIR}")
    endif()
endif()

# 动态库只导出 C API 与 JNI_OnLoad：静态链接进来的 OpenSSL、libdatachannel 符号不得与进程里
# 其他库（JVM、系统组件自带的 OpenSSL）冲突。Windows 默认只导出 __declspec(dllexport) 的符号。
if(GORC_BUILD_SHARED)
    if(APPLE)
        target_link_options(gorc_engine PRIVATE
            "LINKER:-exported_symbols_list,${CMAKE_CURRENT_SOURCE_DIR}/engine/exports.apple.txt"
            "LINKER:-dead_strip")
    elseif(NOT WIN32)
        target_link_options(gorc_engine PRIVATE
            "LINKER:--version-script=${CMAKE_CURRENT_SOURCE_DIR}/engine/exports.map"
            "LINKER:--exclude-libs,ALL"
            "LINKER:--gc-sections")
    endif()
endif()

# ---- 测试（tools/native/build.sh 在主机平台上自动运行）----
if(GORC_BUILD_TESTS)
    enable_testing()
    # 脱敏函数不在导出表里，直接把源文件编进测试程序。
    add_executable(gorc_redact_test engine/test/redact_test.cpp engine/src/util/log.cpp)
    target_include_directories(gorc_redact_test PRIVATE engine/include engine/src)
    add_test(NAME redact COMMAND gorc_redact_test)

    add_executable(gorc_loopback_test engine/test/loopback_test.c)
    target_link_libraries(gorc_loopback_test PRIVATE gorc_engine)
    add_test(NAME loopback COMMAND gorc_loopback_test)
endif()
