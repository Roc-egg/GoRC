#!/usr/bin/env bash
# Go远程服务端一键安装与更新：信令服务 + Caddy（自动 HTTPS）+ coturn 中继。说明见同目录 README.md。
#
#   sudo ./gorc-server.sh install --domain gorc.example.com   安装；重复执行是安全的，密钥和设备码都会保留
#   sudo ./gorc-server.sh install --ip                        没有域名或域名没有备案：直接用公网 IP，证书也签给 IP
#   sudo gorc-server update                                   更新到 GitHub 上的最新版本，失败自动退回
#   sudo gorc-server update --package <安装包.tar.gz>          用本地安装包更新
#   sudo gorc-server status                                   查看运行状态
#   sudo gorc-server compose <参数…>                           直接调用 docker compose，如 compose logs -f turn
#
# install 的可选参数：
#   --package <文件>         用本地安装包，不从 GitHub 下载
#   --external-ip <IP>       公网 IP（网卡上只有内网 IP 时写 公网/内网）；给出后不再核对域名解析
#   --no-caddy               443 已由你自己的反向代理提供，不启动 Caddy
#   --docker-mirror <名称>   没装 Docker 时从镜像站安装：Aliyun 或 AzureChinaCloud
#
# 安装位置是 /opt/gorc：deploy/.env 是唯一的配置，backups/ 是每次更新前的备份。
# shellcheck disable=SC1111 # 中文文案里的全角引号
set -euo pipefail

readonly APP_DIR=/opt/gorc
readonly DEPLOY_DIR=$APP_DIR/deploy
readonly ENV_FILE=$DEPLOY_DIR/.env
readonly RELEASE_URL=https://github.com/Roc-egg/GoRC/releases/latest/download
readonly KEEP_BACKUPS=5
# coturn 镜像以 nobody 运行，证书私钥只给它读。
readonly TURN_UID=65534

work_dir=""

info() { echo "==> $*"; }
warn() { echo "警告：$*" >&2; }
die() {
  echo "错误：$*" >&2
  exit 1
}

# shellcheck disable=SC2329 # 由下面的 trap 调用
cleanup() { if [[ -n $work_dir ]]; then rm -rf "$work_dir"; fi; }
trap cleanup EXIT

# 不用 -f 指定文件：那样会忽略用户放在同目录的 docker-compose.override.yml。
compose() { docker compose --project-directory "$DEPLOY_DIR" "$@"; }

# ---------- 配置 ----------

env_get() {
  [[ -f $ENV_FILE ]] || return 0
  sed -n "s/^$1=//p" "$ENV_FILE" | tail -1
}

env_set() {
  local tmp
  tmp="$(mktemp "$DEPLOY_DIR/.env.XXXXXX")" # mktemp 建的文件只有 root 可读，里面有中继密钥
  if [[ -f $ENV_FILE ]]; then grep -v "^$1=" "$ENV_FILE" >"$tmp" || true; fi
  echo "$1=$2" >>"$tmp"
  mv "$tmp" "$ENV_FILE"
}

caddy_enabled() { [[ $(env_get COMPOSE_PROFILES) == *caddy* ]]; }

is_ipv4() {
  local octet octets
  [[ $1 =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]] || return 1
  IFS=. read -ra octets <<<"$1"
  for octet in "${octets[@]}"; do ((10#$octet <= 255)) || return 1; done
}

# ---------- 安装包 ----------

is_package() { [[ -f $1/VERSION && -f $1/deploy/docker-compose.yml && -f $1/server/Dockerfile && -x $1/server/build/install/server/bin/server ]]; }

unpack() {
  mkdir -p "$work_dir/package"
  tar -xzf "$1" -C "$work_dir/package" --strip-components=1 --no-same-owner || die "无法解压 $1"
  is_package "$work_dir/package" || die "$1 不是 Go远程的服务端安装包"
}

latest_package_name() {
  curl -fsSL --retry 3 -m 60 -o "$work_dir/SHA256SUMS" "$RELEASE_URL/SHA256SUMS" ||
    die "连不上 GitHub。可以在别的电脑下载安装包、传到服务器，再用 --package 指定。"
  sed -n 's/^[0-9a-f]\{64\}[ *]*\(GoRC-.*-server\.tar\.gz\)$/\1/p' "$work_dir/SHA256SUMS" | head -1
}

download() {
  info "下载 $1"
  curl -fL --progress-bar --retry 3 -o "$work_dir/$1" "$RELEASE_URL/$1" || die "下载失败：$1"
  (cd "$work_dir" && grep "[ *]$1\$" SHA256SUMS | sha256sum -c --quiet -) || die "$1 的校验值不对，已放弃安装"
  unpack "$work_dir/$1"
}

# 把安装包放进 /opt/gorc；.env、证书、备份不在安装包里，不会被动到。
place_files() {
  local from=$1 file
  mkdir -p "$DEPLOY_DIR/certs"
  rm -rf "$APP_DIR/server.new"
  cp -R "$from/server" "$APP_DIR/server.new"
  rm -rf "$APP_DIR/server"
  mv "$APP_DIR/server.new" "$APP_DIR/server"
  for file in docker-compose.yml Caddyfile gorc-server.sh .env.example README.md; do
    # 先写新文件再改名：本脚本可能正从这里运行，原地覆盖会让 bash 读到一半新一半旧的内容。
    cp "$from/deploy/$file" "$DEPLOY_DIR/$file.new"
    mv "$DEPLOY_DIR/$file.new" "$DEPLOY_DIR/$file"
  done
  chmod 755 "$DEPLOY_DIR/gorc-server.sh"
  cp "$from/VERSION" "$APP_DIR/VERSION"
}

# ---------- 环境检查 ----------

ensure_docker() {
  local version
  if ! command -v docker >/dev/null; then
    info "安装 Docker（官方安装脚本 get.docker.com）"
    curl -fsSL --retry 3 -m 60 -o "$work_dir/get-docker.sh" https://get.docker.com || die "无法下载 Docker 安装脚本，请先自行安装 Docker"
    sh "$work_dir/get-docker.sh" ${1:+--mirror "$1"} || die "Docker 安装失败。国内服务器可以加 --docker-mirror Aliyun 重试"
  fi
  if ! docker info >/dev/null 2>&1; then
    systemctl enable --now docker || true
    docker info >/dev/null 2>&1 || die "Docker 没有运行，请检查 systemctl status docker"
  fi
  version="$(docker compose version --short 2>/dev/null || true)"
  version="${version#v}"
  [[ -n $version && $(printf '%s\n' 2.20.0 "$version" | sort -V | head -1) == 2.20.0 ]] ||
    die "需要 Docker Compose 2.20.0 以上（当前：${version:-未安装}），请升级 docker-compose-plugin"
}

# 只在首次启动前检查：之后这些端口就是被我们自己占用的。
check_ports() {
  local port ports=(3478 5349 21880) busy=""
  if caddy_enabled; then ports+=(80 443); fi
  if [[ -n $(compose ps -q 2>/dev/null) ]]; then return 0; fi
  for port in "${ports[@]}"; do
    if [[ -n $(ss -Hltn "sport = :$port") ]]; then busy+=" $port"; fi
  done
  [[ -z $busy ]] || die "端口被占用：${busy# }（用 ss -ltnp 查看是谁）。443 已有 Nginx 时见 README.md“已有 Nginx”，加 --no-caddy 安装。"
}

public_ip() {
  local url ip
  for url in https://checkip.amazonaws.com https://api.ipify.org; do
    ip="$(curl -4fsS --noproxy '*' -m 8 "$url" 2>/dev/null || true)"
    if is_ipv4 "$ip"; then
      echo "$ip"
      return 0
    fi
  done
}

# 云服务器的公网 IP 通常不在网卡上，coturn 需要知道两者的对应关系：写成 公网IP/内网IP。
with_local_ip() {
  local local_ip
  if [[ -n $(ip -4 -o addr show to "$1") ]]; then
    echo "$1"
  else
    local_ip="$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')"
    echo "$1${local_ip:+/$local_ip}"
  fi
}

# 公网 IP 写进 coturn：写错时打洞和中继都会失败，而信令照样正常，很难看出原因，所以装之前先核对。
detect_external_ip() {
  local domain=$1 resolved public
  resolved="$(getent ahostsv4 "$domain" | awk '{print $1}' | sort -u || true)"
  [[ -n $resolved ]] || die "域名 $domain 还没有解析。请先添加一条 A 记录指向这台服务器，生效后再运行。"
  public="$(public_ip)"
  if [[ -z $public ]]; then
    public="$(head -1 <<<"$resolved")"
    warn "查不到本机公网 IP，按域名解析结果使用 ${public}；不对的话用 --external-ip 指定"
  elif ! grep -qxF "$public" <<<"$resolved"; then
    die "域名 $domain 解析到 ${resolved//$'\n'/、}，而本机公网 IP 是 $public。
请把 A 记录改到本机；开了 CDN 代理（如 Cloudflare 的橙色云朵）要关掉，中继流量不能走 CDN。
确认没有问题的话，用 --external-ip $public 跳过这项检查。"
  fi
  with_local_ip "$public"
}

open_firewall() {
  local rule rules=(3478/tcp 3478/udp 5349/tcp 49160-49999/udp)
  if caddy_enabled; then rules+=(80/tcp 443/tcp); fi
  if command -v ufw >/dev/null && [[ $(LC_ALL=C ufw status) == *"Status: active"* ]]; then
    info "在 ufw 放行 ${rules[*]}"
    for rule in "${rules[@]}"; do ufw allow "${rule/-/:}" >/dev/null; done
  elif command -v firewall-cmd >/dev/null && firewall-cmd --state >/dev/null 2>&1; then
    info "在 firewalld 放行 ${rules[*]}"
    for rule in "${rules[@]}"; do
      # 运行时与永久各加一次，不用 --reload：重载会清掉 Docker 写入的规则。
      firewall-cmd -q --add-port="$rule"
      firewall-cmd -q --permanent --add-port="$rule"
    done
  fi
}

# ---------- 启动与证书 ----------

wait_for() {
  local seconds=$1 i
  shift
  for ((i = 0; i < seconds; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

# --noproxy：服务器设了 https_proxy 时，访问本机也会被送去代理。
signal_healthy() { curl -fsS -m 3 --noproxy '*' http://127.0.0.1:21880/healthz; }

# 经本机的 Caddy 访问并校验证书；不走公网 IP，因为不少云服务器从内部访问不了自己的公网地址。
https_healthy() { curl -fsS -m 5 --noproxy '*' --connect-to "$1:443:127.0.0.1:443" "https://$1/healthz"; }

prepare_images() { compose pull --ignore-buildable && compose build --pull signal; }

start_services() {
  # Caddyfile 是挂载进去的，内容变了 compose 不会重建容器，所以每次都重建 caddy；coturn 只在自己的配置变了时重建，不打断中继。
  compose up -d --remove-orphans || return 1
  if caddy_enabled; then compose up -d --force-recreate --no-deps caddy || return 1; fi
  wait_for 60 signal_healthy
}

# 把 Caddy 申请到的证书交给 coturn（turns:，端口 5349）。域名的证书约 60 天续期一次，IP 的约 4 天，由定时任务检查。
sync_certs() {
  local cert dir=$DEPLOY_DIR/certs had_cert=false
  if ! caddy_enabled; then return 0; fi
  # 颁发机构可能是 Let's Encrypt 或 ZeroSSL，目录名不同，取最新的一份。
  # shellcheck disable=SC2016 # 变量在容器里展开
  cert="$(compose exec -T caddy sh -c 'ls -t /data/caddy/certificates/*/"$GORC_DOMAIN"/"$GORC_DOMAIN".crt 2>/dev/null | head -1')"
  [[ -n $cert ]] || return 1
  # 任何一步没读到就不动现有的证书。
  compose exec -T caddy cat "$cert" >"$work_dir/fullchain.pem" || return 1
  compose exec -T caddy cat "${cert%.crt}.key" >"$work_dir/privkey.pem" || return 1
  [[ -s $work_dir/fullchain.pem && -s $work_dir/privkey.pem ]] || return 1
  if cmp -s "$work_dir/fullchain.pem" "$dir/fullchain.pem" && cmp -s "$work_dir/privkey.pem" "$dir/privkey.pem"; then return 0; fi
  if [[ -f $dir/fullchain.pem ]]; then had_cert=true; fi
  install -o $TURN_UID -g $TURN_UID -m 0400 "$work_dir/fullchain.pem" "$work_dir/privkey.pem" "$dir/"
  if $had_cert; then
    compose kill -s SIGUSR2 turn # 重新加载证书，不中断正在进行的中继
  else
    compose restart turn # 启动时没有证书的 coturn 不会监听 5349，只能重启
  fi
  info "中继的 TLS 证书已更新"
}

install_command_and_timer() {
  ln -sfn "$DEPLOY_DIR/gorc-server.sh" /usr/local/bin/gorc-server
  if ! caddy_enabled; then return 0; fi
  if [[ ! -d /run/systemd/system ]]; then
    warn "没有 systemd，请自行每 6 小时执行一次 gorc-server sync-certs，否则中继的 TLS 证书会过期"
    return 0
  fi
  cat >/etc/systemd/system/gorc-certs.service <<EOF
[Unit]
Description=GoRC: copy renewed TLS certificate from Caddy to coturn
After=docker.service

[Service]
Type=oneshot
ExecStart=$DEPLOY_DIR/gorc-server.sh sync-certs
EOF
  cat >/etc/systemd/system/gorc-certs.timer <<EOF
[Unit]
Description=GoRC: periodic TLS certificate sync

[Timer]
# IP 证书只有约 6 天，剩两天左右时续期；多检查几次，错过一次也不会过期。
OnCalendar=*-*-* 00/6:00:00
RandomizedDelaySec=30m
Persistent=true

[Install]
WantedBy=timers.target
EOF
  systemctl daemon-reload
  systemctl enable --now gorc-certs.timer >/dev/null 2>&1 || warn "证书定时任务启动失败，请检查 systemctl status gorc-certs.timer"
}

# ---------- 命令 ----------

cmd_install() {
  local domain="" external_ip="" package="" mirror="" caddy=true cert="" source name public
  # 重复安装时沿用上次的选择，否则会去抢你自己的反向代理的 443。
  if [[ -f $ENV_FILE ]] && ! caddy_enabled; then caddy=false; fi
  while (($#)); do
    case $1 in
      --domain | --external-ip | --package | --docker-mirror)
        (($# >= 2)) || die "$1 后面要跟一个值"
        case $1 in
          --domain) domain=$2 ;;
          --external-ip) external_ip=$2 ;;
          --package) package=$2 ;;
          --docker-mirror) mirror=$2 ;;
        esac
        shift 2
        ;;
      --ip)
        cert=ip
        shift
        ;;
      --no-caddy)
        caddy=false
        shift
        ;;
      *) die "不认识的参数：$1" ;;
    esac
  done

  [[ $cert != ip || -z $domain ]] || die "--domain 和 --ip 只能用一个"
  if [[ -n $external_ip ]] && ! { is_ipv4 "${external_ip%%/*}" && is_ipv4 "${external_ip#*/}"; }; then
    die "--external-ip 的格式是 公网IP 或 公网IP/内网IP"
  fi
  # 重复安装时没有给出 --domain 或 --ip，就沿用上次的。
  if [[ -z $domain && -z $cert ]]; then
    if [[ $(env_get GORC_CERT) == ip ]]; then cert=ip; else domain="$(env_get GORC_DOMAIN)"; fi
  fi
  if [[ $cert == ip ]]; then
    public="${external_ip%%/*}"
    [[ -n $public ]] || public="$(public_ip)"
    [[ -n $public ]] || die "查不到本机的公网 IP，请用 --external-ip 指定"
    domain=$public # 证书、信令与中继的地址都用这个 IP
    [[ -n $external_ip ]] || external_ip="$(with_local_ip "$public")"
  else
    cert=domain
    if [[ -z $domain && -t 0 ]]; then read -rp "指向这台服务器的域名（如 gorc.example.com）：" domain; fi
    domain="${domain,,}"
    [[ $domain =~ ^([a-z0-9]([a-z0-9-]*[a-z0-9])?\.)+[a-z][a-z0-9-]*[a-z0-9]$ ]] ||
      die "请用 --domain 给出域名（只写域名，不带 wss:// 和端口）；没有域名时用 --ip"
    [[ -n $external_ip ]] || external_ip="$(detect_external_ip "$domain")"
  fi

  source="$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."
  if [[ -n $package ]]; then
    unpack "$package"
    source=$work_dir/package
  elif ! is_package "$source"; then
    name="$(latest_package_name)"
    [[ -n $name ]] || die "GitHub 最新版本里还没有服务端安装包。请按 README.md 自己打包，再用 --package 指定。"
    download "$name"
    source=$work_dir/package
  fi

  ensure_docker "$mirror"
  if [[ $(readlink -f "$source") != "$APP_DIR" ]]; then
    info "安装到 $APP_DIR"
    place_files "$source"
  fi

  env_set GORC_DOMAIN "$domain"
  env_set GORC_CERT "$cert"
  env_set GORC_EXTERNAL_IP "$external_ip"
  if [[ -z $(env_get GORC_TURN_SECRET) ]]; then env_set GORC_TURN_SECRET "$(od -An -vtx1 -N32 /dev/urandom | tr -d ' \n')"; fi
  if $caddy; then
    env_set COMPOSE_PROFILES caddy
  else
    env_set COMPOSE_PROFILES ""
    # 没有 Caddy 就没有给 coturn 用的证书，不下发连不上的 turns: 地址。
    env_set GORC_TURN_URLS "turn:$domain:3478?transport=udp,turn:$domain:3478?transport=tcp"
    # 之前用 Caddy 装过的话把它停掉，让出 80 和 443；关掉 profile 后 compose 不会自己停它。
    compose --profile caddy rm -sf caddy >/dev/null 2>&1 || true
  fi

  check_ports
  open_firewall
  info "下载镜像并启动（首次需要几分钟）"
  prepare_images || die "镜像下载或构建失败。国内服务器通常要先配置 Docker 镜像加速，见 README.md“常见问题”。"
  start_services || die "信令服务没有启动，请查看日志：gorc-server compose logs signal"
  install_command_and_timer

  if $caddy; then
    info "为 $domain 申请 HTTPS 证书（最多 2 分钟）"
    if wait_for 120 https_healthy "$domain"; then
      sync_certs || warn "没有找到证书文件，中继的 TLS 端口暂时不可用"
    else
      compose logs --no-log-prefix caddy 2>&1 | grep '"level":"error"' | tail -3 >&2 || true
      if [[ $cert == ip ]]; then
        die "HTTPS 证书没有申请下来，客户端还连不上。常见原因：云安全组没有放行 TCP 80 和 443、$domain 不是这台服务器的公网 IP（可用 --external-ip 指定）。
处理好以后重新运行同一条命令即可。"
      fi
      die "HTTPS 证书没有申请下来，客户端还连不上。常见原因：云安全组没有放行 TCP 80 和 443、域名没有指到本机、大陆服务器没有备案（可以改用 install --ip）。
处理好以后重新运行同一条命令即可。"
    fi
  fi

  echo
  echo "安装完成（$(cat "$APP_DIR/VERSION")）。"
  if ! $caddy; then echo "请让你的反向代理把 https://$domain 转到 127.0.0.1:21880，配置见 $DEPLOY_DIR/README.md。"; fi
  echo "两端客户端在“设置 → 网络 → 信令服务器”都填：wss://$domain"
  echo "中继会自动下发，客户端不用填。请确认云安全组也放行了：TCP 80、443、3478、5349，UDP 3478、49160-49999。"
}

cmd_update() {
  local package="" name current backup
  while (($#)); do
    case $1 in
      --package)
        (($# >= 2)) || die "--package 后面要跟安装包文件"
        package=$2
        shift 2
        ;;
      *) die "不认识的参数：$1" ;;
    esac
  done
  [[ -f $ENV_FILE ]] || die "还没有安装，请先运行 install"
  ensure_docker
  current="$(cat "$APP_DIR/VERSION")"
  if [[ -n $package ]]; then
    unpack "$package"
  else
    name="$(latest_package_name)"
    [[ -n $name ]] || die "GitHub 最新版本里没有服务端安装包，可以用 --package 指定本地安装包"
    if [[ $name == "GoRC-$current-server.tar.gz" ]]; then
      info "已经是最新版本 $current"
      return 0
    fi
    download "$name"
  fi

  info "更新 $current → $(cat "$work_dir/package/VERSION")"
  rm -rf "$APP_DIR/previous"
  mkdir -p "$APP_DIR/previous/deploy"
  cp -R "$APP_DIR/server" "$APP_DIR/VERSION" "$APP_DIR/previous/"
  cp "$DEPLOY_DIR"/{docker-compose.yml,Caddyfile,gorc-server.sh,.env.example,README.md} "$APP_DIR/previous/deploy/"
  place_files "$work_dir/package"

  # 先把镜像准备好再停服务，停机只有几秒。数据库停机后再复制，避免拷到写了一半的 SQLite 文件。
  backup="$APP_DIR/backups/$(date +%Y%m%d-%H%M%S)"
  if prepare_images &&
    (umask 077 && mkdir -p "$backup/signal-data") && cp -p "$ENV_FILE" "$backup/" &&
    compose stop signal && compose cp -a signal:/data/. "$backup/signal-data" &&
    start_services; then
    info "更新完成：$(cat "$APP_DIR/VERSION")，更新前的数据在 $backup"
    # 目录名是时间，按名字排序就是按时间排序；只留最近几份。
    find "$APP_DIR/backups" -mindepth 1 -maxdepth 1 -type d | sort | head -n -$KEEP_BACKUPS | xargs -r rm -rf
    return 0
  fi

  warn "更新失败，正在退回 $current"
  place_files "$APP_DIR/previous"
  if compose build signal && start_services; then die "已退回 $current，服务正常。请根据上面的输出排查后再更新。"; fi
  die "退回 $current 后服务仍未启动，请查看日志：gorc-server compose logs"
}

cmd_status() {
  local domain
  [[ -f $ENV_FILE ]] || die "还没有安装，请先运行 install"
  domain="$(env_get GORC_DOMAIN)"
  echo "版本：$(cat "$APP_DIR/VERSION")    客户端填写：wss://$domain"
  echo
  compose ps --format 'table {{.Service}}\t{{.Status}}'
  echo
  if signal_healthy >/dev/null 2>&1; then echo "信令：正常"; else echo "信令：没有响应（gorc-server compose logs signal）"; fi
  if caddy_enabled; then
    if https_healthy "$domain" >/dev/null 2>&1; then echo "HTTPS：正常"; else echo "HTTPS：不正常（gorc-server compose logs caddy）"; fi
  fi
  if compose exec -T turn turnutils_stunclient 127.0.0.1 >/dev/null 2>&1; then
    echo "中继：正常（只检查了本机，外网能否访问取决于云安全组）"
  else
    echo "中继：没有响应（gorc-server compose logs turn）"
  fi
}

main() {
  local command=${1:-help}
  case $command in
    install | update | status | sync-certs | compose) ;;
    *)
      sed -n '2,/^set -euo/{/^#/!d;s/^# \{0,1\}//;p;}' "${BASH_SOURCE[0]}"
      exit 0
      ;;
  esac
  shift
  [[ $(uname -s) == Linux ]] || die "只能在 Linux 服务器上运行"
  ((EUID == 0)) || die "需要 root 权限，请在命令前加 sudo"
  work_dir="$(mktemp -d)"
  case $command in
    install) cmd_install "$@" ;;
    update) cmd_update "$@" ;;
    status) cmd_status ;;
    sync-certs) sync_certs ;;
    compose) compose "$@" ;;
  esac
}

# 整个脚本先读完再执行：更新时会替换脚本文件自身。
main "$@"
exit
