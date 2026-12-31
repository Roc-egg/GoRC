# Go远程原生引擎 libgorc_engine（ADR-003、ADR-004，docs/02-architecture.md §4）。
#
# 负责全部逐帧/逐包的数据面：WebRTC 传输（libdatachannel）、RTP 扩展与拥塞控制、屏幕采集、
# 平台硬件编解码与渲染、密码学原语（OpenSSL 3.5 LTS）。对外只暴露 include/gorc/engine.h 的 C API，
# Android / 桌面 JVM 经 JNI、iOS / HarmonyOS 经 Kotlin cinterop 调用。
#
# 各平台的完整构建（含 OpenSSL）用 tools/native/build.sh，见 native/README.md。
# 3.25 起支持 add_subdirectory(... SYSTEM)：第三方头文件的告警不受本项目 -Werror 约束。
cmake_minimum_required(VERSION 3.25)
project(gorc_engine VERSION 0.3.4 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
# Windows 用静态 C/C++ 运行时（/MT）：引擎 DLL 不依赖目标机器上的 VC++ 运行库；OpenSSL 静态库以 /Zl 编译，可与之链接。
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")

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
# libSRTP 默认把告警当错误；第三方代码的告警（如鸿蒙工具链的 --gcc-toolchain 未使用）不应让构建失败。
set(ENABLE_WARNINGS_AS_ERRORS OFF CACHE BOOL "" FORCE)
set(OPENSSL_USE_STATIC_LIBS TRUE)
# 鸿蒙工具链的系统名是 OHOS（编译器仍定义 __linux__），usrsctp 只在系统名为 Linux 时定义 _GNU_SOURCE，
# musl 下缺少 u_short/u_int 等 BSD 类型，这里补上。
if(CMAKE_SYSTEM_NAME STREQUAL "OHOS")
    add_compile_definitions(_GNU_SOURCE)
endif()
add_subdirectory(third_party/libdatachannel EXCLUDE_FROM_ALL SYSTEM)
# ---- Opus（被控端的声音，ADR-045）----
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
# 与引擎一样用静态运行库：Opus 默认会改回动态的，两种混在一起链接不过（CMAKE_MSVC_RUNTIME_LIBRARY 见上）。
set(OPUS_STATIC_RUNTIME ON CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
# libdatachannel 把 BUILD_SHARED_LIBS 打开了，Opus 会跟着编成单独的动态库，安装包里就缺一个文件：只在这里关掉。
set(GORC_SHARED_LIBS_BEFORE ${BUILD_SHARED_LIBS})
set(BUILD_SHARED_LIBS OFF)
add_subdirectory(third_party/opus EXCLUDE_FROM_ALL SYSTEM)
set(BUILD_SHARED_LIBS ${GORC_SHARED_LIBS_BEFORE})
get_target_property(GORC_OPUS_TYPE opus TYPE)
if(NOT GORC_OPUS_TYPE STREQUAL "STATIC_LIBRARY")
    message(FATAL_ERROR "Opus 要静态链接进引擎，现在是 ${GORC_OPUS_TYPE}")
endif()

# 引擎自己的密码学原语（engine/src/crypto）也直接用 OpenSSL；子目录里找到的导入目标在顶层不可见，这里再找一次。
find_package(OpenSSL REQUIRED)

# ---- 引擎 ----
if(GORC_BUILD_SHARED)
    add_library(gorc_engine SHARED)
else()
    add_library(gorc_engine STATIC)
endif()

target_sources(gorc_engine PRIVATE
    engine/src/api/engine.cpp
    engine/src/api/peer.cpp
    engine/src/api/input.cpp
    engine/src/api/privacy.cpp
    engine/src/api/session.cpp
    engine/src/cursor/cursor.cpp
    engine/src/rtp/video_receive_handler.cpp
    engine/src/rtp/video_send_handler.cpp
    engine/src/transport/loopback.cpp
    engine/src/transport/peer.cpp
    engine/src/transport/rtc_logging.cpp
    engine/src/api/secret.cpp
    engine/src/crypto/primitives.cpp
    engine/src/util/log.cpp
    engine/src/util/signals.cpp)

# 端到端加密握手用的原语（engine.h：HMAC、HKDF、AES-GCM、Argon2id、P-256，B3）。单独一段，便于与传输、视频部分并行修改。
target_sources(gorc_engine PRIVATE
    engine/src/crypto/symmetric.cpp
    engine/src/crypto/p256.cpp)

# 桌面 Linux（ADR-036）：Android 与鸿蒙的系统名另有取值，这里的 Linux 就是桌面发行版。
if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    set(GORC_LINUX_DESKTOP ON)
    find_package(PkgConfig REQUIRED)
    # 以 Ubuntu 22.04 的版本为下限；开发包见 native/README.md。
    pkg_check_modules(GORC_LINUX REQUIRED IMPORTED_TARGET gstreamer-1.0>=1.20 gstreamer-app-1.0 gstreamer-video-1.0
        gio-2.0 gio-unix-2.0 libsecret-1 x11 xext xtst xfixes xdamage xrandr)
    target_link_libraries(gorc_engine PRIVATE PkgConfig::GORC_LINUX ${CMAKE_DL_LIBS})
    target_compile_definitions(gorc_engine PRIVATE GORC_LINUX_DESKTOP=1)
    target_sources(gorc_engine PRIVATE
        engine/src/platform/linux/gst_common.cpp
        engine/src/platform/linux/session_linux.cpp
        engine/src/platform/linux/x11_common.cpp
        engine/src/platform/linux/portal_session.cpp
        engine/src/platform/linux/screen_capture_x11.cpp
        engine/src/platform/linux/screen_capture_portal.cpp
        engine/src/platform/linux/h264_encoder_gst.cpp
        engine/src/platform/linux/video_source_linux.cpp
        engine/src/platform/linux/video_renderer_linux.cpp
        engine/src/platform/linux/input_linux.cpp
        engine/src/platform/linux/paste_text.cpp
        engine/src/platform/linux/cursor_linux.cpp
        engine/src/platform/linux/secret_store_linux.cpp)
endif()

# 平台安全存储（engine.h：gorc_secret_*）。Android、iOS 由 Kotlin 直接调用系统接口，引擎里只放占位实现。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/secret_store_macos.cpp)
    target_link_libraries(gorc_engine PRIVATE "-framework Security" "-framework CoreFoundation")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/secret_store_windows.cpp)
    target_link_libraries(gorc_engine PRIVATE crypt32)
elseif(CMAKE_SYSTEM_NAME STREQUAL "OHOS")
    target_sources(gorc_engine PRIVATE engine/src/platform/ohos/secret_store_ohos.cpp)
    target_link_libraries(gorc_engine PRIVATE asset_ndk.z)
elseif(NOT GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/secret_store_unsupported.cpp)
endif()
# 视频采集、编解码与渲染（engine.h：gorc_video_*）。ADR-023 先做 macOS（ScreenCaptureKit + VideoToolbox），
# P4 补 Windows（DXGI 桌面复制 + Media Foundation + D3D11），其他平台的视频接口返回 GORC_ERR_NOT_SUPPORTED，
# 传输与数据通道不受影响。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    enable_language(OBJCXX)
    set(GORC_APPLE_VIDEO_SOURCES
        engine/src/platform/apple/display_macos.mm
        engine/src/platform/apple/h264_encoder_apple.mm
        engine/src/platform/apple/video_source_macos.mm
        engine/src/platform/apple/video_renderer_apple.mm)
    target_sources(gorc_engine PRIVATE ${GORC_APPLE_VIDEO_SOURCES})
    # Objective-C++ 用 ARC 管理 Objective-C 对象（与 C++ 的 RAII 一致，不手写 retain/release）。
    set_source_files_properties(${GORC_APPLE_VIDEO_SOURCES} PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
    target_link_libraries(gorc_engine PRIVATE "-framework Foundation" "-framework CoreGraphics"
        "-framework ScreenCaptureKit" "-framework VideoToolbox" "-framework CoreMedia" "-framework CoreVideo"
        "-framework QuartzCore" "-framework AVFoundation")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE
        engine/src/platform/windows/win_common.cpp
        engine/src/platform/windows/display_windows.cpp
        engine/src/platform/windows/d3d11_video.cpp
        engine/src/platform/windows/h264_mf_common.cpp
        engine/src/platform/windows/h264_encoder_hw.cpp
        engine/src/platform/windows/h264_encoder_mf.cpp
        engine/src/platform/windows/h264_decoder_mf.cpp
        engine/src/platform/windows/video_source_windows.cpp
        engine/src/platform/windows/video_renderer_windows.cpp)
    target_link_libraries(gorc_engine PRIVATE d3d11 dxgi mfplat mfuuid ole32 user32 gdi32 delayimp)
    # Windows Server 默认不装“媒体基础”，N/KN 版也可能缺失：mfplat.dll 延迟加载，运行时先探测（win_common.cpp），
    # 缺失时视频接口返回 GORC_ERR_NOT_SUPPORTED，引擎 DLL 照常加载，其余功能不受影响。
    target_link_options(gorc_engine PRIVATE "/DELAYLOAD:mfplat.dll")
elseif(CMAKE_SYSTEM_NAME STREQUAL "iOS")
    # 与 macOS 共用 VideoToolbox + AVSampleBufferDisplayLayer 的接收与 H.264 编码；画面由宿主送入（ADR-032）。
    enable_language(OBJCXX)
    set(GORC_IOS_VIDEO_SOURCES
        engine/src/platform/apple/h264_encoder_apple.mm
        engine/src/platform/apple/video_source_ios.mm
        engine/src/platform/apple/video_renderer_apple.mm)
    target_sources(gorc_engine PRIVATE ${GORC_IOS_VIDEO_SOURCES})
    # -fmodules：对象文件里带上自动链接的框架（LC_LINKER_OPTION），静态库进了 Shared.framework 后，Xcode 链接应用时
    # 自动链接 VideoToolbox 等框架，工程里不用再加设置。
    set_source_files_properties(${GORC_IOS_VIDEO_SOURCES} PROPERTIES COMPILE_OPTIONS "-fobjc-arc;-fmodules;-fcxx-modules")
elseif(CMAKE_SYSTEM_NAME STREQUAL "OHOS")
    # 主控：OH_VideoDecoder 解码直接输出到画面组件 XComponent 的 OHNativeWindow；
    # 被控（只共享画面，ADR-031）：AVScreenCapture → OH_NativeImage → GPU 缩放 → OH_VideoEncoder 的输入窗口。
    target_sources(gorc_engine PRIVATE
        engine/src/platform/ohos/screen_share_ohos.cpp
        engine/src/platform/ohos/video_source_ohos.cpp
        engine/src/platform/ohos/video_renderer_ohos.cpp)
    target_link_libraries(gorc_engine PRIVATE native_media_codecbase native_media_core native_media_vdec native_media_venc
        native_window native_image native_avscreen_capture native_display_manager EGL GLESv3)
elseif(ANDROID)
    # 主控（B8）：AMediaCodec 解码直接输出到画面组件的 Surface；被控（B9，ADR-026）：MediaProjection 的虚拟显示器
    # 直接画进 AMediaCodec 的输入 Surface，MediaProjection 只有 Java 接口，经 screen_capture_jni 调用。
    target_sources(gorc_engine PRIVATE
        engine/src/platform/android/screen_capture_jni.cpp
        engine/src/platform/android/video_source_android.cpp
        engine/src/platform/android/video_renderer_android.cpp)
    target_link_libraries(gorc_engine PRIVATE mediandk android)
elseif(NOT GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE
        engine/src/platform/video_source_unsupported.cpp
        engine/src/platform/video_renderer_unsupported.cpp)
endif()
# 输入注入（engine.h：gorc_input_*）。macOS 用 CGEvent（需要“辅助功能”授权，ADR-023 P3）；
# Windows 用 SendInput（P4），其他平台暂返回 GORC_ERR_NOT_SUPPORTED。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/input_macos.mm)
    set_source_files_properties(engine/src/platform/apple/input_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
    target_link_libraries(gorc_engine PRIVATE "-framework ApplicationServices" "-framework AppKit")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/input_windows.cpp)
    target_link_libraries(gorc_engine PRIVATE user32)
elseif(NOT GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/input_unsupported.cpp)
endif()
# 光标读取（engine.h：gorc_cursor_*，docs/04 §7 光标分离），与输入注入一样只在能被控的桌面平台实现。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/cursor_macos.mm)
    set_source_files_properties(engine/src/platform/apple/cursor_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/cursor_windows.cpp)
    target_link_libraries(gorc_engine PRIVATE gdi32)
elseif(NOT GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/cursor_unsupported.cpp)
endif()
# 隐私屏与锁屏（engine.h：gorc_privacy_screen_*、gorc_session_lock，ADR-034），只在能把窗口排除在采集之外的桌面平台实现。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/privacy_screen_macos.mm)
    set_source_files_properties(engine/src/platform/apple/privacy_screen_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/privacy_screen_windows.cpp)
elseif(NOT GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/privacy_screen_unsupported.cpp)
endif()
# 自动解锁（engine.h：gorc_session_*，ADR-035），只有 macOS 能由普通应用完成。
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/session_unlock_macos.mm)
    set_source_files_properties(engine/src/platform/apple/session_unlock_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
    target_link_libraries(gorc_engine PRIVATE "-framework IOKit" "-framework OpenDirectory")
else()
    target_sources(gorc_engine PRIVATE engine/src/platform/session_unlock_unsupported.cpp)
endif()

# 被控端的声音（engine.h：gorc_audio_*，ADR-045）：编解码与缓冲各平台共用，采集与播放各用系统的。
target_sources(gorc_engine PRIVATE
    engine/src/audio/audio_sender.cpp
    engine/src/audio/audio_receiver.cpp
    engine/src/audio/synthetic.cpp)
target_link_libraries(gorc_engine PRIVATE Opus::opus)
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin" OR CMAKE_SYSTEM_NAME STREQUAL "iOS")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/audio_sink_apple.mm)
    if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
        target_sources(gorc_engine PRIVATE engine/src/platform/apple/audio_source_macos.mm)
        set_source_files_properties(engine/src/platform/apple/audio_source_macos.mm engine/src/platform/apple/audio_sink_apple.mm
                                    PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
        target_link_libraries(gorc_engine PRIVATE "-framework AudioToolbox")
    else()
        target_sources(gorc_engine PRIVATE engine/src/platform/audio_source_unsupported.cpp)
        set_source_files_properties(engine/src/platform/apple/audio_sink_apple.mm
                                    PROPERTIES COMPILE_OPTIONS "-fobjc-arc;-fmodules;-fcxx-modules")
    endif()
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/audio_windows.cpp)
    target_link_libraries(gorc_engine PRIVATE avrt ole32)
elseif(GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/linux/audio_linux.cpp)
elseif(ANDROID)
    target_sources(gorc_engine PRIVATE engine/src/platform/android/audio_android.cpp)
    target_link_libraries(gorc_engine PRIVATE aaudio)
elseif(CMAKE_SYSTEM_NAME STREQUAL "OHOS")
    target_sources(gorc_engine PRIVATE engine/src/platform/audio_source_unsupported.cpp
                                       engine/src/platform/ohos/audio_sink_ohos.cpp)
    target_link_libraries(gorc_engine PRIVATE ohaudio)
endif()

# 不让电脑自己睡眠（engine.h：gorc_keep_awake_set，ADR-046），只有桌面用。
target_sources(gorc_engine PRIVATE engine/src/api/power.cpp)
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/keep_awake_macos.mm)
    set_source_files_properties(engine/src/platform/apple/keep_awake_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
    target_link_libraries(gorc_engine PRIVATE "-framework IOKit")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/keep_awake_windows.cpp)
elseif(GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/linux/keep_awake_linux.cpp)
else()
    target_sources(gorc_engine PRIVATE engine/src/platform/keep_awake_unsupported.cpp)
endif()

# 剪贴板变化计数（engine.h：gorc_clipboard_change_count，ADR-043），只有桌面用。
target_sources(gorc_engine PRIVATE engine/src/api/clipboard.cpp)
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_sources(gorc_engine PRIVATE engine/src/platform/apple/clipboard_macos.mm)
    set_source_files_properties(engine/src/platform/apple/clipboard_macos.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
elseif(WIN32)
    target_sources(gorc_engine PRIVATE engine/src/platform/windows/clipboard_windows.cpp)
elseif(GORC_LINUX_DESKTOP)
    target_sources(gorc_engine PRIVATE engine/src/platform/linux/clipboard_linux.cpp)
else()
    target_sources(gorc_engine PRIVATE engine/src/platform/clipboard_unsupported.cpp)
endif()

target_include_directories(gorc_engine PUBLIC engine/include PRIVATE engine/src)
target_compile_definitions(gorc_engine PRIVATE GORC_ENGINE_BUILDING=1
                           GORC_ENGINE_VERSION_STRING="${PROJECT_VERSION}")
target_link_libraries(gorc_engine PRIVATE LibDataChannel::LibDataChannelStatic OpenSSL::Crypto)

if(MSVC)
    target_compile_options(gorc_engine PRIVATE /W4 /WX /utf-8)
    # windows.h 默认定义 min/max 宏，会与 std::min/std::max 冲突。
    target_compile_definitions(gorc_engine PRIVATE NOMINMAX)
else()
    target_compile_options(gorc_engine PRIVATE -Wall -Wextra -Wpedantic -Werror)
endif()
if(CMAKE_CXX_COMPILER_ID STREQUAL "GNU")
    # GCC 11（Ubuntu 22.04）在 x86_64 上把空的 std::optional 误报成未初始化；Clang 与 MSVC 都不报。保留为告警。
    target_compile_options(gorc_engine PRIVATE -Wno-error=maybe-uninitialized)
endif()
if(CMAKE_SYSTEM_NAME STREQUAL "OHOS")
    # 鸿蒙工具链给每次编译都加 --gcc-toolchain，编译阶段用不到会告警；这不是代码问题。
    target_compile_options(gorc_engine PRIVATE -Wno-unused-command-line-argument)
endif()

if(GORC_WITH_JNI)
    target_sources(gorc_engine PRIVATE engine/src/jni/engine_jni.cpp engine/src/jni/crypto_jni.cpp engine/src/jni/rtc_jni.cpp)
    if(ANDROID)
        target_sources(gorc_engine PRIVATE engine/src/platform/android/native_window_jni.cpp)
    endif()
    if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
        # 桌面 macOS 的远程画面经 JAWT 挂到 AWT 窗口；libjawt 在运行时 dlsym，不在链接期依赖。
        target_sources(gorc_engine PRIVATE engine/src/platform/apple/jawt_layer_macos.mm engine/src/platform/apple/full_screen_macos.mm
                       engine/src/platform/apple/input_method_macos.mm)
        set_source_files_properties(engine/src/platform/apple/jawt_layer_macos.mm engine/src/platform/apple/full_screen_macos.mm
                                    engine/src/platform/apple/input_method_macos.mm
                                    PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
        target_compile_definitions(gorc_engine PRIVATE GORC_WITH_JAWT=1)
    elseif(WIN32)
        # 桌面 Windows 经 JAWT 取画面组件的 HWND；jawt.dll 在运行时加载，不在链接期依赖。
        target_sources(gorc_engine PRIVATE engine/src/platform/windows/jawt_hwnd_windows.cpp
                                           engine/src/platform/windows/borderless_window.cpp)
        target_compile_definitions(gorc_engine PRIVATE GORC_WITH_JAWT=1)
    elseif(GORC_LINUX_DESKTOP)
        # 桌面 Linux 经 JAWT 取画面组件的 X11 窗口；libjawt 在运行时加载。
        target_sources(gorc_engine PRIVATE engine/src/platform/linux/jawt_x11_linux.cpp)
        target_compile_definitions(gorc_engine PRIVATE GORC_WITH_JAWT=1)
    endif()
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
    # 中文 Windows 上 MSVC 把没有 BOM 的源码当 GBK 读，测试里的中文会断开（引擎本体在上面单独设了）。
    if(MSVC)
        add_compile_options(/utf-8)
    endif()
    enable_testing()
    # 脱敏函数不在导出表里，直接把源文件编进测试程序。
    add_executable(gorc_redact_test engine/test/redact_test.cpp engine/src/util/log.cpp)
    target_include_directories(gorc_redact_test PRIVATE engine/include engine/src)
    add_test(NAME redact COMMAND gorc_redact_test)

    # SPS 尺寸解析是只有头文件的内部工具，直接编进测试程序。
    add_executable(gorc_sps_test engine/test/sps_test.cpp)
    target_include_directories(gorc_sps_test PRIVATE engine/include engine/src)
    add_test(NAME sps COMMAND gorc_sps_test)

    # 接收端的排序、补包与组帧同样只有头文件（docs/04 §6）。
    add_executable(gorc_frame_assembler_test engine/test/frame_assembler_test.cpp)
    target_include_directories(gorc_frame_assembler_test PRIVATE engine/include engine/src)
    add_test(NAME frame_assembler COMMAND gorc_frame_assembler_test)

    # 声音的抖动缓冲（docs/04 §10），同样只有头文件。
    add_executable(gorc_jitter_buffer_test engine/test/jitter_buffer_test.cpp)
    target_include_directories(gorc_jitter_buffer_test PRIVATE engine/include engine/src)
    add_test(NAME jitter_buffer COMMAND gorc_jitter_buffer_test)

    # 传输层反馈的编解码与带宽估计的闭环仿真（docs/04 §4）。
    add_executable(gorc_congestion_test engine/test/congestion_test.cpp)
    target_include_directories(gorc_congestion_test PRIVATE engine/include engine/src)
    add_test(NAME congestion COMMAND gorc_congestion_test)

    add_executable(gorc_loopback_test engine/test/loopback_test.c)
    target_link_libraries(gorc_loopback_test PRIVATE gorc_engine)
    add_test(NAME loopback COMMAND gorc_loopback_test)

    add_executable(gorc_crypto_test engine/test/crypto_test.c)
    target_link_libraries(gorc_crypto_test PRIVATE gorc_engine)
    add_test(NAME crypto COMMAND gorc_crypto_test)

    # 两个对端在 127.0.0.1 上建链：5 条预协商数据通道收发；macOS 上再用合成画面走一遍 H.264 编码、RTP、组帧与解码。
    add_executable(gorc_peer_test engine/test/peer_test.cpp)
    target_link_libraries(gorc_peer_test PRIVATE gorc_engine)
    add_test(NAME peer COMMAND gorc_peer_test)

    # 声音从合成音源走到解码（ADR-045），不碰声卡。
    add_executable(gorc_audio_test engine/test/audio_test.cpp)
    target_link_libraries(gorc_audio_test PRIVATE gorc_engine)
    add_test(NAME audio COMMAND gorc_audio_test)

    # 丢包、乱序下的视频（docs/04 §6）：两端之间插一个本机 UDP 代理。用 POSIX 套接字，在 macOS 与 Linux 主机上跑。
    if(NOT WIN32)
        add_executable(gorc_loss_test engine/test/loss_test.cpp)
        target_link_libraries(gorc_loss_test PRIVATE gorc_engine)
        add_test(NAME loss COMMAND gorc_loss_test)
        set_tests_properties(loss PROPERTIES SKIP_RETURN_CODE 77)

        # “强制中继”不能让对方看到本机地址（docs/02 §5.2）：用 libjuice 自带的 TURN 服务器，在本机走一遍。
        add_executable(gorc_relay_test engine/test/relay_test.cpp)
        target_include_directories(gorc_relay_test PRIVATE engine/src)
        target_link_libraries(gorc_relay_test PRIVATE gorc_engine LibJuice::LibJuiceStatic)
        add_test(NAME relay COMMAND gorc_relay_test)
    endif()

    # 系统收回编码会话后要能接着出画面（iOS 切到后台就会收回）；不在导出表里，直接把源文件编进测试程序。
    if(APPLE)
        add_executable(gorc_encoder_test engine/test/encoder_test.mm engine/src/platform/apple/h264_encoder_apple.mm
            engine/src/util/log.cpp)
        target_include_directories(gorc_encoder_test PRIVATE engine/include engine/src)
        target_compile_options(gorc_encoder_test PRIVATE -fobjc-arc)
        target_link_libraries(gorc_encoder_test PRIVATE "-framework Foundation" "-framework CoreMedia"
            "-framework CoreVideo" "-framework VideoToolbox")
        add_test(NAME encoder COMMAND gorc_encoder_test)
        # 没有编码器的虚拟机上返回 77，记为跳过。
        set_tests_properties(encoder PROPERTIES SKIP_RETURN_CODE 77)
    endif()

    # macOS 剪贴板里的文件（ADR-044）：不在导出表里，直接把源文件编进测试程序。
    if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
        add_executable(gorc_clipboard_test engine/test/clipboard_test.mm engine/src/platform/apple/clipboard_macos.mm)
        target_include_directories(gorc_clipboard_test PRIVATE engine/include engine/src)
        target_compile_options(gorc_clipboard_test PRIVATE -fobjc-arc)
        target_link_libraries(gorc_clipboard_test PRIVATE "-framework AppKit")
        add_test(NAME clipboard COMMAND gorc_clipboard_test)
    endif()

    # X11 上真实的屏幕采集、呈现与键鼠（ADR-036）：会占用整个屏幕，只在 GORC_TEST_DISPLAY 指明的专用 X 服务器上跑。
    if(GORC_LINUX_DESKTOP)
        add_executable(gorc_x11_test engine/test/x11_test.cpp)
        target_link_libraries(gorc_x11_test PRIVATE gorc_engine PkgConfig::GORC_LINUX)
        add_test(NAME x11 COMMAND gorc_x11_test)
        set_tests_properties(x11 PROPERTIES SKIP_RETURN_CODE 77)
    endif()

    add_executable(gorc_secret_test engine/test/secret_test.c)
    target_link_libraries(gorc_secret_test PRIVATE gorc_engine)
    add_test(NAME secret COMMAND gorc_secret_test "${CMAKE_CURRENT_BINARY_DIR}/secret-test-data")
    # 系统安全存储不可用（CI 上钥匙串被锁等）时测试返回 77，记为跳过而不是失败。
    set_tests_properties(secret PROPERTIES SKIP_RETURN_CODE 77)
endif()
