#!/usr/bin/env bash
# 构建 iOS 未签名 IPA（ADR-022）：不上架 App Store，用户用自己的 Apple ID 或开发者证书重签后安装。
#
# 用法：tools/ios/package-unsigned-ipa.sh
#
# 产物写到 build/ios/：
#   GoRC-<版本>-unsigned.ipa          未签名 IPA（Payload/GoRC.app）
#   GoRC-<版本>-unsigned.ipa.sha256   SHA-256 校验值
#
# 以 CODE_SIGNING_ALLOWED=NO 编译 Release：不需要开发者账号，也不会读取本机 Local.xcconfig 里的团队 ID 进行签名。
# Xcode 的“Compile Kotlin Framework”构建阶段会调用 Gradle 编译 Shared.framework，首次运行较慢。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"

# 版本号唯一来源是 libs.versions.toml（docs/05 §9），IPA 文件名与之一致。
version="$(sed -n 's/^app-versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' gradle/libs.versions.toml)"
[[ -n "$version" ]] || { echo "无法从 gradle/libs.versions.toml 读取 app-versionName" >&2; exit 1; }

out="$root/build/ios"
derived="$out/DerivedData"
ipa_name="GoRC-${version}-unsigned.ipa"
mkdir -p "$out"
rm -f "$out/$ipa_name" "$out/$ipa_name.sha256"

# 原生引擎（含 OpenSSL、libdatachannel）以静态库嵌入 Shared.framework；已是最新时脚本只做检查，很快返回。
echo "==> 编译原生引擎（ios-arm64）"
"$root/tools/native/build.sh" ios-arm64

echo "==> 编译 Release（不签名）"
xcodebuild -quiet \
  -project iosApp/iosApp.xcodeproj \
  -scheme iosApp \
  -configuration Release \
  -sdk iphoneos \
  -destination 'generic/platform=iOS' \
  -derivedDataPath "$derived" \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" \
  build

app="$derived/Build/Products/Release-iphoneos/GoRC.app"
[[ -d "$app" ]] || { echo "没有找到编译产物：$app" >&2; exit 1; }

# 必须确认确实未签名：误带上本机的开发证书签名会把开发者身份发布出去。
# codesign 对未签名包返回非零，先取输出再判断，避免 pipefail 把结果当成失败。
signature="$(codesign -dv "$app" 2>&1 || true)"
if [[ "$signature" != *"not signed at all"* ]]; then
  echo "GoRC.app 带有签名，拒绝打包：" >&2
  echo "$signature" >&2
  exit 1
fi

echo "==> 打包 IPA"
# 不用 EXIT trap 清理临时目录：macOS 自带的 bash 3.2 在 set -e 且有 EXIT trap 时，未定义变量报错会以 0 退出，
# 失败会被当成成功。临时目录放在 build/ios 下，开始和结束各清理一次，失败时残留也只在构建目录里。
stage="$out/.stage"
rm -rf "$stage"
mkdir -p "$stage/Payload"
# ditto 保留符号链接与扩展属性，与 Xcode 导出的 IPA 结构一致。
ditto "$app" "$stage/Payload/GoRC.app"
(cd "$stage" && zip -qry "$out/$ipa_name" Payload)
(cd "$out" && shasum -a 256 "$ipa_name" >"$ipa_name.sha256" && shasum -a 256 -c "$ipa_name.sha256" >/dev/null)
rm -rf "$stage"

bundle_id="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app/Info.plist")"
bundle_version="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$app/Info.plist")"
[[ "$bundle_version" == "$version" ]] || { echo "IPA 版本 ${bundle_version} 与 libs.versions.toml 的 ${version} 不一致" >&2; exit 1; }

echo "==> 完成：${out}/${ipa_name}（${bundle_id} ${bundle_version}，未签名）"
ls -lh "$out/$ipa_name"
