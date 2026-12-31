#!/usr/bin/env bash
# 原生引擎各平台构建（docs/02 §4.4、native/README.md）：先编 OpenSSL，再用 CMake 编引擎与 libdatachannel，
# 最后把产物汇集到 native/out/<平台>/lib/，Gradle 打包与 cinterop 只从那里取。
#
# 用法：tools/native/build.sh [--debug] <平台>...
#   macos-arm64 macos-x86_64      桌面 JVM 用的 libgorc_engine.dylib（含 JNI）
#   ios-arm64 iossim-arm64        合并了全部依赖的静态库 libgorc_engine.a（cinterop 嵌入）
#   android-arm64-v8a android-x86_64   libgorc_engine.so（含 JNI，静态 libc++）
#   ohos-arm64-v8a                鸿蒙 libgorc_engine.so（cinterop 链接）
#   linux-x86_64 linux-arm64      桌面 Linux 的 libgorc_engine.so（含 JNI）；要在对应架构的 Linux 上编译（ADR-036）
#   host                          当前 Mac 或 Linux 的架构
#   all                           Mac 上能编的全部（不含 host 与 Linux）
# Windows 用 tools/native/build-windows.ps1。
#
# 环境变量（可选）：ANDROID_NDK_ROOT、OHOS_NDK_HOME（指向含 native/ 的 OpenHarmony SDK 目录）、JAVA_HOME、CMAKE。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
NATIVE="$ROOT/native"
OPENSSL_SRC="$NATIVE/third_party/openssl"
DATACHANNEL_SRC="$NATIVE/third_party/libdatachannel"
BUILD_TYPE=Release
JOBS="$(sysctl -n hw.ncpu 2>/dev/null || nproc)"

# 最低系统版本与 ADR-012 一致。
MACOS_MIN=13.0
IOS_MIN=15.0
ANDROID_API=26

die() {
  echo "错误：$*" >&2
  exit 1
}

log() { echo "==> $*"; }

version_at_least() { # $1 >= $2
  [ "$(printf '%s\n%s\n' "$2" "$1" | sort -V | head -n1)" = "$2" ]
}

# CMake ≥ 3.25（native/CMakeLists.txt 用到 add_subdirectory SYSTEM）。依次找 ${CMAKE}、PATH、DevEco、Android SDK。
find_cmake() {
  local candidates=()
  [ -n "${CMAKE:-}" ] && candidates+=("$CMAKE")
  command -v cmake >/dev/null 2>&1 && candidates+=("$(command -v cmake)")
  candidates+=("/Applications/DevEco-Studio.app/Contents/sdk/default/openharmony/native/build-tools/cmake/bin/cmake")
  local sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  if [ -d "$sdk/cmake" ]; then
    while IFS= read -r dir; do candidates+=("$sdk/cmake/$dir/bin/cmake"); done < <(ls "$sdk/cmake" | sort -rV)
  fi
  for candidate in "${candidates[@]}"; do
    [ -x "$candidate" ] || continue
    local version
    version="$("$candidate" --version | head -n1 | awk '{print $3}')"
    if version_at_least "$version" 3.25; then
      echo "$candidate"
      return
    fi
  done
  die "找不到 3.25 以上的 CMake：安装 cmake，或在 Android SDK Manager 安装 CMake 3.31，或设置 CMAKE"
}

find_ninja() {
  local cmake_dir
  cmake_dir="$(dirname "$1")"
  if [ -x "$cmake_dir/ninja" ]; then
    echo "$cmake_dir/ninja"
  elif command -v ninja >/dev/null 2>&1; then
    command -v ninja
  else
    die "找不到 ninja"
  fi
}

find_android_ndk() {
  local ndk="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"
  if [ -z "$ndk" ]; then
    local sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
    # 固定用 r28：与 docs/02 §3.1、native/README.md 一致。
    local version
    version="$(ls "$sdk/ndk" 2>/dev/null | grep '^28\.' | sort -V | tail -n1 || true)"
    [ -n "$version" ] && ndk="$sdk/ndk/$version"
  fi
  [ -f "$ndk/build/cmake/android.toolchain.cmake" ] || die "找不到 Android NDK r28：设置 ANDROID_NDK_ROOT"
  echo "$ndk"
}

find_ohos_native() {
  local candidates=()
  [ -n "${OHOS_NDK_HOME:-}" ] && candidates+=("$OHOS_NDK_HOME/native" "$OHOS_NDK_HOME")
  candidates+=("/Applications/DevEco-Studio.app/Contents/sdk/default/openharmony/native")
  for candidate in "${candidates[@]}"; do
    if [ -f "$candidate/build/cmake/ohos.toolchain.cmake" ]; then
      echo "$candidate"
      return
    fi
  done
  die "找不到 OpenHarmony NDK：安装 DevEco Studio 或设置 OHOS_NDK_HOME"
}

find_java_home() {
  if [ -n "${JAVA_HOME:-}" ] && [ -f "$JAVA_HOME/include/jni.h" ]; then
    echo "$JAVA_HOME"
  elif [ -x /usr/libexec/java_home ] && /usr/libexec/java_home >/dev/null 2>&1; then
    /usr/libexec/java_home
  else
    local java
    java="$(command -v javac 2>/dev/null || true)"
    java="${java:+$(dirname "$(dirname "$(readlink -f "$java")")")}"
    [ -f "$java/include/jni.h" ] || die "找不到 JDK（需要 jni.h）：设置 JAVA_HOME"
    echo "$java"
  fi
}

host_tag() {
  case "$(uname -s)" in
    Darwin) echo darwin-x86_64 ;; # NDK 在 Apple Silicon 上也是这个目录（通用二进制）
    Linux) echo linux-x86_64 ;;
    *) die "不支持的构建主机：$(uname -s)" ;;
  esac
}

check_sources() {
  [ -f "$OPENSSL_SRC/Configure" ] && [ -f "$DATACHANNEL_SRC/deps/libjuice/CMakeLists.txt" ] ||
    die "缺少第三方源码：git submodule update --init --recursive"
}

# ---- OpenSSL ----------------------------------------------------------------------------------

build_openssl() {
  local platform="$1" prefix="$2" work="$3"
  local revision
  revision="$(git -C "$OPENSSL_SRC" rev-parse HEAD)"
  local stamp="$prefix/.gorc-openssl-$revision"
  if [ -f "$stamp" ]; then
    log "[$platform] OpenSSL 已是最新（$(git -C "$OPENSSL_SRC" describe --tags 2>/dev/null || echo "$revision")）"
    return
  fi
  log "[$platform] 编译 OpenSSL"
  rm -rf "$work" "$prefix"
  mkdir -p "$work"

  # 只要 libssl/libcrypto 静态库：不编译命令行工具、测试、文档；关掉引擎不需要的旧算法、动态加载与 QUIC。
  local options=(no-shared no-tests no-apps no-docs no-ui-console no-legacy no-module no-dso no-engine
    no-quic no-comp "--prefix=$prefix" "--openssldir=$prefix/ssl" --libdir=lib)
  local target extra=() env_vars=()
  case "$platform" in
    macos-arm64) target=darwin64-arm64-cc extra=("-mmacosx-version-min=$MACOS_MIN") ;;
    macos-x86_64) target=darwin64-x86_64-cc extra=("-mmacosx-version-min=$MACOS_MIN") ;;
    ios-arm64) target=ios64-xcrun extra=("-mios-version-min=$IOS_MIN") ;;
    iossim-arm64) target=iossimulator-arm64-xcrun extra=("-mios-simulator-version-min=$IOS_MIN") ;;
    android-arm64-v8a | android-x86_64)
      local ndk
      ndk="$(find_android_ndk)"
      [ "$platform" = android-arm64-v8a ] && target=android-arm64 || target=android-x86_64
      extra=("-D__ANDROID_API__=$ANDROID_API" -fPIC)
      env_vars=("ANDROID_NDK_ROOT=$ndk" "PATH=$ndk/toolchains/llvm/prebuilt/$(host_tag)/bin:$PATH")
      ;;
    linux-x86_64) target=linux-x86_64 extra=(-fPIC) ;;
    linux-arm64) target=linux-aarch64 extra=(-fPIC) ;;
    ohos-arm64-v8a)
      # OpenSSL 没有鸿蒙目标：按 linux-aarch64 配置，用包装脚本把 --target/--sysroot 固定给 OHOS 的 clang。
      local ohos
      ohos="$(find_ohos_native)"
      cat >"$work/ohos-clang" <<EOF
#!/bin/sh
exec "$ohos/llvm/bin/clang" --target=aarch64-linux-ohos --sysroot="$ohos/sysroot" "\$@"
EOF
      chmod +x "$work/ohos-clang"
      target=linux-aarch64 extra=(-fPIC)
      env_vars=("CC=$work/ohos-clang" "AR=$ohos/llvm/bin/llvm-ar" "RANLIB=$ohos/llvm/bin/llvm-ranlib")
      ;;
    *) die "未知平台：$platform" ;;
  esac

  if ! (cd "$work" && env ${env_vars[@]+"${env_vars[@]}"} "$OPENSSL_SRC/Configure" "$target" "${options[@]}" ${extra[@]+"${extra[@]}"} &&
    env ${env_vars[@]+"${env_vars[@]}"} make -j"$JOBS" build_libs && env ${env_vars[@]+"${env_vars[@]}"} make install_dev) >"$work/build.log" 2>&1; then
    tail -n 40 "$work/build.log" >&2
    die "[$platform] OpenSSL 编译失败，完整日志：$work/build.log"
  fi
  touch "$stamp"
}

# ---- 引擎 -------------------------------------------------------------------------------------

build_engine() {
  local platform="$1" openssl="$2" work="$3" out="$4"
  local cmake ninja
  cmake="$(find_cmake)"
  ninja="$(find_ninja "$cmake")"
  log "[$platform] 编译引擎（${BUILD_TYPE}，$("$cmake" --version | head -n1)）"

  local targets=(gorc_engine) run_tests=0
  local args=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja" "-DCMAKE_BUILD_TYPE=$BUILD_TYPE"
    "-DOPENSSL_ROOT_DIR=$openssl" "-DOPENSSL_INCLUDE_DIR=$openssl/include"
    "-DOPENSSL_SSL_LIBRARY=$openssl/lib/libssl.a" "-DOPENSSL_CRYPTO_LIBRARY=$openssl/lib/libcrypto.a")
  case "$platform" in
    macos-*)
      args+=("-DCMAKE_OSX_ARCHITECTURES=${platform#macos-}" "-DCMAKE_OSX_DEPLOYMENT_TARGET=$MACOS_MIN"
        -DGORC_WITH_JNI=ON "-DJAVA_HOME=$(find_java_home)")
      # 与本机同架构时顺带编译并运行引擎单元测试（脱敏规则、数据通道回环）。
      if [ "$platform" = "macos-$(uname -m)" ]; then
        args+=(-DGORC_BUILD_TESTS=ON)
        targets+=(gorc_redact_test gorc_sps_test gorc_frame_assembler_test gorc_jitter_buffer_test gorc_congestion_test gorc_loopback_test gorc_secret_test gorc_crypto_test gorc_peer_test gorc_audio_test
          gorc_loss_test gorc_relay_test gorc_encoder_test gorc_clipboard_test)
        run_tests=1
      fi
      ;;
    ios-arm64 | iossim-arm64)
      local sysroot=iphoneos
      [ "$platform" = iossim-arm64 ] && sysroot=iphonesimulator
      args+=(-DCMAKE_SYSTEM_NAME=iOS "-DCMAKE_OSX_SYSROOT=$sysroot" -DCMAKE_OSX_ARCHITECTURES=arm64
        "-DCMAKE_OSX_DEPLOYMENT_TARGET=$IOS_MIN" -DGORC_BUILD_SHARED=OFF)
      ;;
    android-*)
      local ndk
      ndk="$(find_android_ndk)"
      args+=("-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" "-DANDROID_ABI=${platform#android-}"
        "-DANDROID_PLATFORM=android-$ANDROID_API" -DANDROID_STL=c++_static -DGORC_WITH_JNI=ON)
      ;;
    linux-*)
      [ "$(uname -s)-$(uname -m | sed 's/aarch64/arm64/')" = "Linux-${platform#linux-}" ] ||
        die "$platform 要在 ${platform#linux-} 的 Linux 上编译（依赖系统的 GStreamer 等开发包，见 native/README.md）"
      args+=(-DGORC_WITH_JNI=ON "-DJAVA_HOME=$(find_java_home)" -DGORC_BUILD_TESTS=ON)
      targets+=(gorc_redact_test gorc_sps_test gorc_frame_assembler_test gorc_jitter_buffer_test gorc_congestion_test gorc_loopback_test gorc_secret_test gorc_crypto_test gorc_peer_test gorc_audio_test
        gorc_loss_test gorc_relay_test gorc_x11_test)
      run_tests=1
      ;;
    ohos-arm64-v8a)
      local ohos
      ohos="$(find_ohos_native)"
      args+=("-DCMAKE_TOOLCHAIN_FILE=$ohos/build/cmake/ohos.toolchain.cmake" -DOHOS_ARCH=arm64-v8a
        -DOHOS_STL=c++_static -DOHOS_PLATFORM=OHOS)
      ;;
  esac

  if ! ("$cmake" -S "$NATIVE" -B "$work" "${args[@]}" && "$cmake" --build "$work" --target "${targets[@]}" -j "$JOBS") \
    >"$work.log" 2>&1; then
    tail -n 60 "$work.log" >&2
    die "[$platform] 引擎编译失败，完整日志：$work.log"
  fi
  if [ "$run_tests" = 1 ]; then
    log "[$platform] 运行引擎单元测试"
    local ctest=("$(dirname "$cmake")/ctest" --test-dir "$work" --output-on-failure)
    # Linux 上另开一个虚拟屏幕，连真实的屏幕采集、呈现与键鼠一起测（没装 xvfb 时这一项跳过）；不碰当前桌面。
    if [[ "$platform" == linux-* ]] && command -v xvfb-run >/dev/null; then
      ctest=(xvfb-run -a -s "-screen 0 1280x800x24" sh -c 'GORC_TEST_DISPLAY="$DISPLAY" XDG_SESSION_TYPE=x11 exec "$@"' sh "${ctest[@]}")
    fi
    "${ctest[@]}" || die "[$platform] 引擎单元测试失败"
  fi

  rm -rf "$out"
  mkdir -p "$out/lib"
  case "$platform" in
    macos-*) cp "$work/libgorc_engine.dylib" "$out/lib/" ;;
    ios-arm64 | iossim-arm64)
      # cinterop 只能嵌入一个静态库：把引擎、libdatachannel 及其子依赖、OpenSSL 合并成 libgorc_engine.a。
      local archives=()
      while IFS= read -r archive; do archives+=("$archive"); done < <(find "$work" -name '*.a' | sort)
      xcrun libtool -static -no_warning_for_no_symbols -o "$out/lib/libgorc_engine.a" \
        "${archives[@]}" "$openssl/lib/libssl.a" "$openssl/lib/libcrypto.a"
      ;;
    android-* | ohos-* | linux-*) cp "$work/libgorc_engine.so" "$out/lib/" ;;
  esac
  {
    echo "platform=$platform"
    echo "buildType=$BUILD_TYPE"
    echo "openssl=$(git -C "$OPENSSL_SRC" describe --tags 2>/dev/null || git -C "$OPENSSL_SRC" rev-parse HEAD)"
    echo "libdatachannel=$(git -C "$DATACHANNEL_SRC" describe --tags 2>/dev/null || git -C "$DATACHANNEL_SRC" rev-parse HEAD)"
    echo "engineCommit=$(git -C "$ROOT" rev-parse --short HEAD)"
  } >"$out/BUILD_INFO"
  log "[$platform] 完成：$(ls "$out/lib")"
}

build_platform() {
  local platform="$1"
  local base="$NATIVE/build/$platform"
  build_openssl "$platform" "$base/openssl" "$base/openssl-build"
  build_engine "$platform" "$base/openssl" "$base/engine-$(echo "$BUILD_TYPE" | tr '[:upper:]' '[:lower:]')" \
    "$NATIVE/out/$platform"
}

# ---- 入口 -------------------------------------------------------------------------------------

ALL_PLATFORMS=(macos-arm64 macos-x86_64 ios-arm64 iossim-arm64 android-arm64-v8a android-x86_64 ohos-arm64-v8a)
platforms=()
for arg in "$@"; do
  case "$arg" in
    --debug) BUILD_TYPE=Debug ;;
    host)
      case "$(uname -s)" in
        Darwin) platforms+=("macos-$(uname -m)") ;;
        Linux) platforms+=("linux-$(uname -m | sed 's/aarch64/arm64/')") ;;
        *) die "host 只支持 macOS 与 Linux；Windows 用 tools/native/build-windows.ps1" ;;
      esac
      ;;
    all) platforms+=("${ALL_PLATFORMS[@]}") ;;
    -h | --help)
      sed -n '2,16p' "$0"
      exit 0
      ;;
    *) platforms+=("$arg") ;;
  esac
done
[ "${#platforms[@]}" -gt 0 ] || die "请指定平台，见 --help"
check_sources
for platform in "${platforms[@]}"; do
  build_platform "$platform"
done
