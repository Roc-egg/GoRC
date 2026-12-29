#!/usr/bin/env bash
# 生成 macOS 发布包的签名证书（ADR-039）：自签名、名字只有“GoRC”，不含任何个人信息。
#
# 用法：tools/macos/create-signing-cert.sh <目录>
#
# 写到 <目录>/：
#   gorc-macos-signing.p12        证书与私钥
#   gorc-macos-signing.password   它的密码
# 证书的 SHA-1 指纹打印到标准输出。
#
# 发布用的那一张已经生成过了，不要再生成：换了证书，系统就把新版本当成另一个应用，用户要重新允许录屏与辅助功能。
# 这个脚本现在只用来给“提交检查”生成一张用完就丢的（.github/workflows/check.yml）。
set -euo pipefail

[[ $# -eq 1 ]] || { echo "用法：$0 <目录>" >&2; exit 2; }
[[ "$(uname -s)" == Darwin ]] || { echo "要在 macOS 上运行" >&2; exit 1; }
mkdir -p "$1"
p12="$1/gorc-macos-signing.p12"
password="$1/gorc-macos-signing.password"
[[ ! -e "$p12" && ! -e "$password" ]] || { echo "$1 里已经有签名证书，不覆盖" >&2; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
umask 077
cat > "$work/openssl.cnf" <<'CONF'
[req]
distinguished_name = subject
x509_extensions = usage
prompt = no
[subject]
CN = GoRC
[usage]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature
extendedKeyUsage = critical, codeSigning
CONF
# 用系统自带的 LibreSSL：OpenSSL 3 默认的 PKCS#12 加密方式，系统的钥匙串导入不了。
openssl=/usr/bin/openssl
"$openssl" rand -hex 24 > "$password"
# 有效期 30 年：换证书的代价见上。
"$openssl" req -x509 -newkey rsa:3072 -nodes -sha256 -days 10950 -config "$work/openssl.cnf" \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2> /dev/null
"$openssl" pkcs12 -export -name GoRC -inkey "$work/key.pem" -in "$work/cert.pem" -out "$p12" -passout "file:$password"
"$openssl" x509 -in "$work/cert.pem" -noout -fingerprint -sha1 | sed 's/.*=//; s/://g'
