#!/usr/bin/env bash
# 打 Ubuntu 安装包（ADR-036）：Compose 生成的应用目录（内置 JRE 与引擎）+ 桌面菜单项，依赖写进包信息，由 apt 一并安装。
#
# 用法：tools/linux/package-deb.sh
#   先编译引擎：tools/native/build.sh host
#
# 产物写到 build/linux/：
#   GoRC-<版本>-linux-<amd64|arm64>.deb          sudo apt install ./<文件> 安装
#   GoRC-<版本>-linux-<amd64|arm64>.deb.sha256   SHA-256 校验值
#
# 只能打当前架构的包，并且要在 Ubuntu 22.04 上打：引擎依赖编译时的 glibc 与 GStreamer 版本，在更新的系统上打的包装不进 22.04。
# 不用 jpackage 自带的 .deb：它只会按动态库推算依赖，GStreamer 的编解码插件是运行时加载的，推算不出来，装好后没有画面。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"

[[ "$(uname -s)" == Linux ]] || { echo "要在 Linux 上运行" >&2; exit 1; }
arch="$(dpkg --print-architecture)"
case "$arch" in
  amd64) engine=linux-x86_64 ;;
  arm64) engine=linux-arm64 ;;
  *) echo "不支持的架构：$arch" >&2; exit 1 ;;
esac
[[ -f "native/out/$engine/lib/libgorc_engine.so" ]] || { echo "缺少引擎，先运行 tools/native/build.sh host" >&2; exit 1; }

# 版本号唯一来源是 libs.versions.toml（docs/05 §9）。
version="$(sed -n 's/^app-versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' gradle/libs.versions.toml)"
[[ -n "$version" ]] || { echo "无法从 gradle/libs.versions.toml 读取 app-versionName" >&2; exit 1; }

echo "==> 生成应用目录"
./gradlew :desktopApp:createDistributable
app="desktopApp/build/compose/binaries/main/app/GoRC"
[[ -x "$app/bin/GoRC" ]] || { echo "没有找到 $app/bin/GoRC" >&2; exit 1; }

echo "==> 打包"
out="$root/build/linux"
package="GoRC-$version-linux-$arch.deb"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
mkdir -p "$out" "$stage/DEBIAN" "$stage/usr/lib" "$stage/usr/bin" "$stage/usr/share/applications" \
  "$stage/usr/share/icons/hicolor/256x256/apps" "$stage/usr/share/doc/gorc"
cp -R "$app" "$stage/usr/lib/gorc"
ln -s ../lib/gorc/bin/GoRC "$stage/usr/bin/gorc"
cp desktopApp/src/main/resources/gorc-icon.png "$stage/usr/share/icons/hicolor/256x256/apps/com.go.rc.png"
cp LICENSE "$stage/usr/share/doc/gorc/copyright"
cp THIRD_PARTY_NOTICES.md "$stage/usr/share/doc/gorc/"

# StartupWMClass 与窗口的 WM_CLASS 一致，任务栏才会把窗口归到这个图标下（AWT 用主类名）。
cat >"$stage/usr/share/applications/com.go.rc.desktop" <<'DESKTOP'
[Desktop Entry]
Type=Application
Name=GoRC
Name[zh_CN]=Go远程
Comment=End-to-end encrypted remote control
Comment[zh_CN]=端到端加密的跨平台远程控制
Exec=/usr/bin/gorc
Icon=com.go.rc
Terminal=false
Categories=Network;RemoteAccess;
Keywords=remote;desktop;远程;
StartupWMClass=com-go-rc-desktop-MainKt
DESKTOP

# 依赖分四组：引擎直接链接的；GStreamer 的编解码、呈现与 PipeWire 插件（ADR-036）；Java 界面要的；libGL 供界面渲染。
# 硬件编解码的显卡驱动由系统自己带。门户、钥匙环与中文字体在 Ubuntu 桌面上都有，最小安装没有时由 Recommends 带上。
depends=(
  "libc6 (>= 2.35)" "libstdc++6 (>= 11)" "libglib2.0-0 (>= 2.72)" "libsecret-1-0"
  "libx11-6" "libxext6" "libxtst6" "libxfixes3" "libxdamage1" "libxrandr2" "libxi6" "libxrender1"
  "libgstreamer1.0-0 (>= 1.20)" "libgstreamer-plugins-base1.0-0 (>= 1.20)"
  "gstreamer1.0-plugins-base" "gstreamer1.0-plugins-good" "gstreamer1.0-plugins-bad" "gstreamer1.0-plugins-ugly"
  "gstreamer1.0-libav" "gstreamer1.0-x" "gstreamer1.0-gl" "gstreamer1.0-pipewire"
  "libasound2" "libfontconfig1" "libfreetype6" "libgl1"
)
printf -v joined '%s, ' "${depends[@]}"
cat >"$stage/DEBIAN/control" <<CONTROL
Package: gorc
Version: $version
Architecture: $arch
Maintainer: GoRC <https://github.com/Roc-egg/GoRC/issues>
Installed-Size: $(du -sk --exclude=DEBIAN "$stage" | cut -f1)
Depends: ${joined%, }
Recommends: xdg-desktop-portal, gnome-keyring | org.freedesktop.secrets, fonts-noto-cjk, gstreamer1.0-pulseaudio
Section: net
Priority: optional
Homepage: https://github.com/Roc-egg/GoRC
Description: Go远程 - 开源、端到端加密的跨平台远程控制
 控制或被控制 Android、iOS、HarmonyOS、Windows、macOS 与 Linux 设备。
CONTROL

chmod -R u=rwX,go=rX "$stage"
# xz 而不是默认的 zstd：下载更小，旧一些的 dpkg 也能解。
dpkg-deb --root-owner-group -Zxz --build "$stage" "$out/$package" >/dev/null
(cd "$out" && sha256sum "$package" >"$package.sha256")

echo "==> 完成：$out/$package"
ls -lh "$out/$package"
