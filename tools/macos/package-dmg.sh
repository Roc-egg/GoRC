#!/usr/bin/env bash
# 打 macOS 安装包（DMG，Apple 芯片），用固定的证书签名（ADR-039）。
#
# 用法：tools/macos/package-dmg.sh
#   先编译引擎：tools/native/build.sh host
#
# 产物写到 build/macos/：
#   GoRC-<版本>-macos-arm64.dmg
#   GoRC-<版本>-macos-arm64.dmg.sha256   SHA-256 校验值
#
# 环境变量：
#   GORC_MACOS_SIGNING_DIR    证书所在目录（create-signing-cert.sh 的格式），默认 ~/.gorc-release
#   GORC_MACOS_SIGNING_CERT   证书的 SHA-1 指纹，默认为发布用的那一张；“提交检查”用临时证书时才改
#
# 证书只放进一个临时的钥匙串，不写登录钥匙串，用完删掉。没有证书就失败，不会悄悄打出临时签名的包：那样的包发出去，
# 用户更新后要重新允许录屏与辅助功能。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"

[[ "$(uname -s)-$(uname -m)" == Darwin-arm64 ]] || { echo "要在 Apple 芯片的 Mac 上运行" >&2; exit 1; }
[[ -f native/out/macos-arm64/lib/libgorc_engine.dylib ]] || { echo "缺少引擎，先运行 tools/native/build.sh host" >&2; exit 1; }

# 版本号唯一来源是 libs.versions.toml（docs/05 §9）。
version="$(sed -n 's/^app-versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' gradle/libs.versions.toml)"
[[ -n "$version" ]] || { echo "无法从 gradle/libs.versions.toml 读取 app-versionName" >&2; exit 1; }

signing="${GORC_MACOS_SIGNING_DIR:-$HOME/.gorc-release}"
certificate="${GORC_MACOS_SIGNING_CERT:-867B2039862B0FD033F5692773185CD867C78374}"
p12="$signing/gorc-macos-signing.p12"
password="$signing/gorc-macos-signing.password"
[[ -s "$p12" && -s "$password" ]] || { echo "没有签名证书：$p12（说明见 docs/05 §9）" >&2; exit 1; }

work="$(mktemp -d)"
keychain="$work/signing.keychain-db"
mount="$work/mount"
cleanup() {
  [[ ! -d "$mount" ]] || hdiutil detach -quiet -force "$mount" 2> /dev/null || true
  security delete-keychain "$keychain" 2> /dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT

echo "==> 准备签名证书"
secret="$(/usr/bin/openssl rand -hex 24)"
security create-keychain -p "$secret" "$keychain"
security unlock-keychain -p "$secret" "$keychain"
security set-keychain-settings "$keychain" # 不自动锁上
security import "$p12" -k "$keychain" -P "$(cat "$password")" -T /usr/bin/codesign > /dev/null
# 允许 codesign 直接用私钥，否则会弹窗等人点。
security set-key-partition-list -S apple-tool:,apple: -s -k "$secret" "$keychain" > /dev/null
# codesign 找证书链时只看搜索列表里的钥匙串（man codesign 的 --keychain），不加进去 macOS 15 上签不了。删掉钥匙串时会一起移出列表。
searched=()
while IFS= read -r item; do searched+=("$item"); done < <(security list-keychains -d user | sed 's/^ *"//; s/"$//')
security list-keychains -d user -s ${searched[@]+"${searched[@]}"} "$keychain"

echo "==> 打包"
./gradlew :desktopApp:packageDmg "-Pgorc.macos.signIdentity=$certificate" "-Pgorc.macos.signKeychain=$keychain"

out="$root/build/macos"
name="GoRC-$version-macos-arm64.dmg"
mkdir -p "$out"
rm -f "$out/$name" "$out/$name.sha256"
images=(desktopApp/build/compose/binaries/main/dmg/*.dmg)
[[ ${#images[@]} -eq 1 && -f "${images[0]}" ]] || { echo "应当只有一个 DMG：${images[*]}" >&2; exit 1; }
cp "${images[0]}" "$out/$name"

echo "==> 检查 DMG 里的应用"
mkdir "$mount"
# DMG 带许可协议，要输入 Y 才挂载。
echo Y | PAGER=cat hdiutil attach -nobrowse -readonly -noautoopen -mountpoint "$mount" "$out/$name" > /dev/null
codesign --verify --deep --strict "$mount/GoRC.app"
expected="designated => identifier \"com.go.rc\" and certificate leaf = H\"$(tr '[:upper:]' '[:lower:]' <<< "$certificate")\""
actual="$(codesign --display --requirements - "$mount/GoRC.app" 2> /dev/null)"
[[ "$actual" == "$expected" ]] || { printf '签名不是用固定的证书：\n  应为 %s\n  实为 %s\n' "$expected" "$actual" >&2; exit 1; }

(cd "$out" && shasum -a 256 "$name" > "$name.sha256")
echo "==> 完成：build/macos/$name"
