#!/usr/bin/env bash
# 安装在 Ubuntu 上编译、测试与打包所需的软件包（ADR-036）；JDK 21 另装。CI 与本机用同一份清单。
#
# 用法：tools/linux/install-build-deps.sh
#
# 发布用的包要在 Ubuntu 22.04 上编译（tools/linux/package-deb.sh）；22.04 自带的 CMake 3.22 太旧，这里另装一份到 /usr/local。
set -euo pipefail

run=()
[[ "$(id -u)" == 0 ]] || run=(sudo)

export DEBIAN_FRONTEND=noninteractive
"${run[@]}" apt-get update -qq
"${run[@]}" apt-get install -y -qq --no-install-recommends \
  build-essential ninja-build perl pkg-config git curl ca-certificates file binutils \
  libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev libsecret-1-dev \
  libx11-dev libxext-dev libxtst-dev libxfixes-dev libxdamage-dev libxrandr-dev \
  gstreamer1.0-plugins-base gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-plugins-ugly \
  gstreamer1.0-libav gstreamer1.0-pulseaudio gstreamer1.0-x gstreamer1.0-gl libgl1-mesa-dri \
  xvfb xauth dbus gnome-keyring

CMAKE_VERSION=3.31.10
current="$(cmake --version 2>/dev/null | sed -n 's/^cmake version //p' || true)"
if [[ -z "$current" ]] || ! printf '3.25\n%s\n' "$current" | sort -V -C; then
  case "$(uname -m)" in
    x86_64) sha256=3cb3dd247b6a1de2d0f4b20c6fd4326c9024e894cebc9dc8699758887e566ca7 ;;
    aarch64) sha256=a343c6294f770742904e6a6792e0956b5ff8212abfb63cac99237de2e210fa0f ;;
    *) echo "不支持的架构：$(uname -m)" >&2; exit 1 ;;
  esac
  archive="$(mktemp)"
  trap 'rm -f "$archive"' EXIT
  curl -fsSL --retry 3 -o "$archive" \
    "https://github.com/Kitware/CMake/releases/download/v$CMAKE_VERSION/cmake-$CMAKE_VERSION-linux-$(uname -m).tar.gz"
  echo "$sha256  $archive" | sha256sum -c --quiet
  "${run[@]}" tar xzf "$archive" -C /usr/local --strip-components=1
fi
cmake --version | head -1
