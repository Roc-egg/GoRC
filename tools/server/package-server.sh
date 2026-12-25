#!/usr/bin/env bash
# 打服务端安装包：信令服务 + 部署文件（docker compose、Caddy、一键脚本），服务器上不需要 JDK 和源码。
#
# 用法：tools/server/package-server.sh
#
# 产物写到 build/server/：
#   GoRC-<版本>-server.tar.gz          安装包，用法见 deploy/README.md
#   GoRC-<版本>-server.tar.gz.sha256   SHA-256 校验值
#
# 与 CPU 架构无关：服务端是 JVM 程序，镜像在服务器上构建。发布时由 .github/workflows/release.yml 调用同一个脚本。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"

# 版本号唯一来源是 libs.versions.toml（docs/05 §9）。
version="$(sed -n 's/^app-versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' gradle/libs.versions.toml)"
[[ -n "$version" ]] || { echo "无法从 gradle/libs.versions.toml 读取 app-versionName" >&2; exit 1; }

out="$root/build/server"
name="GoRC-${version}-server"
rm -rf "${out:?}/$name" "$out/$name.tar.gz" "$out/$name.tar.gz.sha256"
mkdir -p "$out/$name/server/build/install" "$out/$name/deploy"

echo "==> 编译信令服务"
./gradlew :server:installDist

echo "==> 打包"
# 目录结构与仓库一致，docker-compose.yml 里的 ../server 在两处都成立。只列出要带的文件，不会混入本机的 deploy/.env 和证书。
cp server/Dockerfile "$out/$name/server/"
cp -R server/build/install/server "$out/$name/server/build/install/"
cp deploy/docker-compose.yml deploy/Caddyfile deploy/.env.example deploy/gorc-server.sh deploy/README.md "$out/$name/deploy/"
cp LICENSE THIRD_PARTY_NOTICES.md "$out/$name/"
echo "$version" >"$out/$name/VERSION"
# macOS 的 tar 默认附带扩展属性（._ 文件），在 Linux 上解压会多出垃圾文件和告警。
(cd "$out" && COPYFILE_DISABLE=1 tar --no-xattrs -czf "$name.tar.gz" "$name" && shasum -a 256 "$name.tar.gz" >"$name.tar.gz.sha256")
rm -rf "${out:?}/$name"

echo "==> 完成：$out/$name.tar.gz"
ls -lh "$out/$name.tar.gz"
