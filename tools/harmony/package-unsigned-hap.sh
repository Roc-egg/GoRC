#!/usr/bin/env bash
# 在本机构建未签名的鸿蒙 HAP（docs/02 §9）。
#
# 用法：tools/harmony/package-unsigned-hap.sh [debug|release]（默认 debug）
#
# 产物写到 build/harmony/：
#   GoRC-<版本>-harmonyos-arm64-<模式>-unsigned.hap          未签名 HAP，安装前需用自己的华为账号签名
#   GoRC-<版本>-harmonyos-arm64-<模式>-unsigned.hap.sha256   SHA-256 校验值
#
# GitHub 构建机没有鸿蒙 SDK（命令行工具需登录华为账号下载），鸿蒙包只能在装有 DevEco Studio 的本机构建。
# 环境变量 DEVECO_HOME 指向 DevEco Studio 的 Contents 目录，默认 /Applications/DevEco-Studio.app/Contents。
set -euo pipefail

mode="${1:-debug}"
case "$mode" in
  debug) gradle_mode="Debug" ;;
  release) gradle_mode="Release" ;;
  *) echo "用法：$0 [debug|release]" >&2; exit 2 ;;
esac

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
deveco="${DEVECO_HOME:-/Applications/DevEco-Studio.app/Contents}"
node_bin="$deveco/tools/node/bin"
ohpm="$deveco/tools/ohpm/bin/ohpm"
hvigor="$deveco/tools/hvigor/bin/hvigorw.js"
for tool in "$node_bin/node" "$ohpm" "$hvigor" "$deveco/sdk/default/sdk-pkg.json"; do
  [[ -e "$tool" ]] || { echo "找不到 DevEco Studio 组件：${tool}（可用 DEVECO_HOME 指定）" >&2; exit 1; }
done

# DevEco 生成的签名配置写在 build-profile.json5，存在时 hvigor 会产出签名包；签名材料也不得提交（docs/05 §9）。
# 发现本机签名配置时拒绝构建，而不是悄悄打出一个带个人证书的包。
if ! grep -Eq '"signingConfigs"[[:space:]]*:[[:space:]]*\[[[:space:]]*\]' "$root/harmonyApp/build-profile.json5"; then
  echo "harmonyApp/build-profile.json5 的 signingConfigs 不为空。未签名构建前请先还原：" >&2
  echo "  git checkout harmonyApp/build-profile.json5" >&2
  exit 1
fi

version="$(sed -n 's/^app-versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$root/gradle/libs.versions.toml")"
build_number="$(sed -n 's/^app-versionCode[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$root/gradle/libs.versions.toml")"
[[ -n "$version" && -n "$build_number" ]] || { echo "无法从 gradle/libs.versions.toml 读取版本号" >&2; exit 1; }

echo "==> 校验版本号并构建鸿蒙 ${mode} 动态库"
(cd "$root" && ./gradlew -Pgorc.ohos=true checkVersionConsistency ":shared:publish${gradle_mode}BinariesToHarmonyApp" --console=plain -q)

echo "==> 安装 OHPM 依赖并打包 HAP"
export PATH="$node_bin:$PATH" DEVECO_SDK_HOME="$deveco/sdk"
(cd "$root/harmonyApp" && "$ohpm" install --all >/dev/null)
(cd "$root/harmonyApp" && node "$hvigor" --mode module -p module=entry@default -p product=default \
  -p "buildMode=$mode" assembleHap --no-daemon >/dev/null)
outputs="$root/harmonyApp/entry/build/default/outputs/default"
hap="$outputs/entry-default-unsigned.hap"
[[ -f "$hap" ]] || { echo "没有生成未签名 HAP：$hap" >&2; exit 1; }
[[ ! -e "$outputs/entry-default-signed.hap" ]] || { echo "构建意外生成了签名 HAP" >&2; exit 1; }

echo "==> 校验 HAP"
python3 -I - "$hap" "$version" "$build_number" <<'PY'
import json, struct, sys, zipfile

path, version, build = sys.argv[1], sys.argv[2], int(sys.argv[3])
with zipfile.ZipFile(path) as hap:
    names = set(hap.namelist())
    summary = json.loads(hap.read("pack.info"))["summary"]
# libkn.so 是 Kotlin/Compose 共享库，libentry.so 是 NAPI 胶水，libgorc_engine.so 是 libkn.so 依赖的原生引擎；
# 缺任何一个应用都启动不了。
required = ["libs/arm64-v8a/libkn.so", "libs/arm64-v8a/libentry.so", "libs/arm64-v8a/libgorc_engine.so"]
missing = [name for name in required if name not in names]
if missing:
    sys.exit(f"HAP 缺少文件：{missing}")
app = summary["app"]
if app["bundleName"] != "com.go.rc" or app["version"]["name"] != version or app["version"]["code"] != build:
    sys.exit(f"HAP 包名或版本不符：{app}")
# 签名工具会在中央目录前插入以 <hap sign block> 结尾的签名块。
data = open(path, "rb").read()
end = data.rfind(b"PK\x05\x06")
directory_offset = struct.unpack("<I", data[end + 16:end + 20])[0]
if b"<hap sign block>" in data[max(0, directory_offset - 64):directory_offset]:
    sys.exit("HAP 带有签名块")
PY

out="$root/build/harmony"
name="GoRC-${version}-harmonyos-arm64-${mode}-unsigned.hap"
mkdir -p "$out"
cp "$hap" "$out/$name"
(cd "$out" && shasum -a 256 "$name" >"$name.sha256" && shasum -a 256 -c "$name.sha256" >/dev/null)

echo "==> 完成：${out}/${name}（未签名，安装前需自行签名）"
ls -lh "$out/$name"
