# 服务器安装指南

跨网络连接需要一台有公网 IP 的服务器。一键脚本 `gorc-server.sh` 会在上面装好三个容器（架构见 [docs/02 §7](../docs/02-architecture.md)）：

| 组件 | 作用 | 对外端口 |
|---|---|---|
| 信令服务（`server/`） | 分配设备码、查在线、转发握手消息、签发临时中继凭据 | 不直接对外，经 Caddy |
| Caddy | 自动申请和续期 HTTPS 证书，提供 `wss://` | TCP 80、443 |
| coturn | STUN（打洞）与 TURN（打洞失败时转发） | UDP/TCP 3478，TCP 5349，UDP 49160–49999 |

服务端看不到画面、输入和剪贴板：信令只转发加密握手，中继只转发密文。

## 1. 准备

1. **服务器**：1 核 1 GB 内存起，Ubuntu 22.04+ 或 Debian 12+（其他带 systemd 的发行版只要能装 Docker 也可以）。中继流量走服务器带宽，4 Mbps 的画面每小时约 1.8 GB 出站。
2. **域名**：添加一条 A 记录指向服务器公网 IP，如 `gorc.example.com`。用 Cloudflare 时要关掉代理（灰色云朵），中继流量不能走 CDN。没有域名也可以，直接用公网 IP，见下面的说明。
3. **云安全组**：在云厂商控制台放行上表的端口。服务器自己的 ufw / firewalld 由脚本放行，云安全组脚本改不了。

> 中国大陆的服务器，域名没有备案时会被云厂商拦截：证书可能碰巧申请下来，但客户端的连接会被重置。拦截认的是域名，没有备案时可以改用公网 IP（安装时用 `--ip`），或者选香港、海外的服务器。换成 80、443 以外的端口不能代替备案，云厂商同样会监测，随时可能被拦。

## 2. 安装

在服务器上运行（换成自己的域名），脚本会从 GitHub 下载最新版本（v0.3.0 起）的安装包：

```bash
curl -fsSLO https://raw.githubusercontent.com/Roc-egg/GoRC/main/deploy/gorc-server.sh
sudo bash gorc-server.sh install --domain gorc.example.com
```

没有域名，或域名没有备案时，直接用公网 IP：

```bash
sudo bash gorc-server.sh install --ip
```

证书由 Let's Encrypt 签给这个 IP，有效期约 6 天，自动续期，所以 80 端口要一直放行。下文的域名都换成这个 IP。

脚本会依次核对域名解析、安装 Docker（没有时）、生成密钥、放行防火墙、启动服务、申请证书。中途失败时按提示处理，再运行同一条命令即可，密钥和设备码不会变。

**服务器连不上 GitHub，或要用自己改过的版本**：先得到安装包 `GoRC-<版本>-server.tar.gz`，从 [Release](https://github.com/Roc-egg/GoRC/releases/latest) 下载，或在有 JDK 的开发机上用 `tools/server/package-server.sh` 打包（产物在 `build/server/`），再上传到服务器安装：

```bash
scp GoRC-*-server.tar.gz root@<服务器IP>:                        # 在自己的电脑上
tar xzf GoRC-*-server.tar.gz                                    # 以下在服务器上
sudo ./GoRC-*-server/deploy/gorc-server.sh install --domain gorc.example.com
```

## 3. 客户端设置

两端都在“设置 → 网络 → 信令服务器”填 `wss://gorc.example.com`，首页显示“在线”和设备码后就能互相连接。**中继服务器一栏不用填**，信令会自动下发。

连接后工具栏显示“P2P”说明打洞成功，显示“中继”说明流量在走服务器。

## 4. 更新

```bash
sudo gorc-server update                                         # 从 GitHub 更新到最新版本
sudo gorc-server update --package GoRC-<版本>-server.tar.gz      # 用自己打的安装包
```

更新前会备份配置和设备登记库（`/opt/gorc/backups/`，保留最近 5 份），新版本启动不了时自动退回旧版本。信令中断几秒，客户端会自动重连；中继只在自己的配置或版本有变化时重启。

## 5. 日常维护

| 要做的事 | 命令 |
|---|---|
| 查看状态 | `sudo gorc-server status` |
| 看日志 | `sudo gorc-server compose logs -f signal`（或 `caddy`、`turn`） |
| 改配置 | 编辑 `/opt/gorc/deploy/.env`，再运行 `sudo gorc-server compose up -d` |
| 换域名，或从 IP 换成域名 | `sudo gorc-server install --domain <新域名>` |
| 改用公网 IP，或 IP 变了 | `sudo gorc-server install --ip` |
| 停止 / 启动 | `sudo gorc-server compose stop` / `sudo gorc-server compose up -d` |

换了域名或 IP 后，客户端里填的地址也要改；设备码不变。

找不到 `gorc-server` 命令时（部分发行版的 sudo 不搜索 `/usr/local/bin`），用完整路径 `/opt/gorc/deploy/gorc-server.sh`。

**设备登记库**（Docker 卷 `deploy_signal-data`）丢失后，所有设备都会分到新设备码。换服务器时把备份里的 `signal-data` 复制过去（用 `sudo ls /opt/gorc/backups` 查看备份）：

```bash
sudo gorc-server compose stop signal
sudo gorc-server compose cp -a <备份目录>/signal-data/. signal:/data
sudo gorc-server compose start signal
```

**卸载**（会删除设备登记库和证书）：

```bash
sudo gorc-server compose --profile caddy down -v
sudo systemctl disable --now gorc-certs.timer
sudo rm -rf /opt/gorc /usr/local/bin/gorc-server /etc/systemd/system/gorc-certs.{service,timer}
```

## 6. 常见问题

| 现象 | 处理 |
|---|---|
| 提示域名没有解析，或解析到别的 IP | 检查 A 记录；关掉 CDN 代理；刚改的解析等几分钟 |
| 证书申请不下来 | 安全组放行 TCP 80 和 443；大陆服务器检查备案。日志：`sudo gorc-server compose logs caddy` |
| 装好时能连，重启客户端后连不上 | 用浏览器打开 `http://<域名>`，跳到云厂商的拦截页就是域名没有备案。改用 `sudo gorc-server install --ip`，客户端填 `wss://<公网IP>` |
| 国内下载 Docker 失败 | 安装时加 `--docker-mirror Aliyun` |
| 国内拉取镜像失败 | 在 `/etc/docker/daemon.json` 配置云厂商提供的 `registry-mirrors`，`sudo systemctl restart docker` 后重试 |
| 设备在线，但连不上或一直“正在连接” | 多半是 UDP 没放行：检查安全组的 UDP 3478 和 49160–49999 |
| 公司或酒店网络连不上 | 该网络可能封了 UDP。Windows、macOS、Android、iOS、鸿蒙客户端目前只支持 UDP 中继，只有网页版能用 TCP/TLS 中继 |

## 7. 已有 Nginx

443 已被占用时加 `--no-caddy`，由你的 Nginx 提供证书和转发：

```bash
sudo ./gorc-server.sh install --domain gorc.example.com --no-caddy
```

```nginx
server {
    listen 443 ssl;
    server_name gorc.example.com;
    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:21880;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;                    # 必须保留：客户端的认证签名绑定主机名（docs/03 §5.1）
        proxy_set_header X-Forwarded-For $remote_addr;  # 覆盖而不是追加，否则来源 IP 可以伪造
        proxy_read_timeout 120s;                        # 要大于心跳间隔（25 秒）
    }
}
```

这种方式不提供 TLS 中继（5349），其余功能相同。

## 8. 配置项

`/opt/gorc/deploy/.env`，由脚本生成；不用脚本时，在 `deploy/` 里复制 `.env.example` 为 `.env`，执行 `./gradlew :server:installDist` 后运行 `docker compose up -d`。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `GORC_DOMAIN` | 必填 | 信令与中继共用的域名；没有域名时为公网 IP |
| `GORC_CERT` | `domain` | 证书签给域名（`domain`）还是 IP（`ip`），要与上一项一致 |
| `GORC_EXTERNAL_IP` | 必填 | 公网 IP；网卡上只有内网 IP 时为 `公网IP/内网IP` |
| `GORC_TURN_SECRET` | 必填 | 信令与 coturn 共用的密钥，脚本随机生成 |
| `COMPOSE_PROFILES` | `caddy` | 留空则不启动 Caddy |
| `GORC_TURN_URLS`、`GORC_STUN_URLS` | 由域名得出 | 下发给客户端的中继与 STUN 地址，逗号分隔 |
| `GORC_TURN_MAX_BPS` | `0` | 单个中继会话的带宽上限，单位**字节/秒**，`0` 为不限；`1250000` 约为 10 Mbps |

信令服务自身还支持以下环境变量，需要时写在同目录的 `docker-compose.override.yml` 里（`docker-compose.yml` 更新时会被覆盖）：

```yaml
services:
  signal:
    environment:
      GORC_TURN_TTL_SECONDS: "3600"
```


| 变量 | 默认值 | 说明 |
|---|---|---|
| `GORC_PORT` | `21880` | 信令端口（`/healthz`、`/v1/info`、`/v1/signal`） |
| `GORC_DB_PATH` | 镜像中 `/data/gorc-signal.db` | SQLite 设备登记库 |
| `GORC_TURN_TTL_SECONDS` | `86400` | 临时中继凭据有效期 |
| `GORC_TRUST_PROXY` | `false`（compose 中为 `true`） | 按 `X-Forwarded-For` 识别来源 IP；只有在可信反向代理之后才能开 |
| `GORC_HEARTBEAT_SECONDS` | `25` | 客户端心跳间隔；空闲超过两倍即断开 |
| `GORC_AUTH_TIMEOUT_MS` | `10000` | 连接后完成认证的时限 |
| `GORC_METRICS_HOST` | `127.0.0.1`（镜像中 `0.0.0.0`） | Prometheus 指标绑定地址 |
| `GORC_METRICS_PORT` | `21881` | 指标端口，`0` 为关闭；只给内网 |
| `GORC_LIMIT_HELLO_PER_IP_PER_MINUTE` | `10` | 每个来源 IP 每分钟可建立的连接数；`0` 为不限，只用于压测 |

也可以只自建中继：设备之间用第三方公共服务器牵线（“设置 → 网络 → 公共服务器”，ADR-040），在“中继服务器”一栏填自己的 coturn 地址、用户名与密码，两边网络不能直连时就走它。coturn 要改用静态长期凭据（`lt-cred-mech` 与 `user=用户名:密码`），本目录的配置用的是信令服务器签发的临时凭据。

## 9. 压测

```bash
./gradlew :server:installDist
GORC_LIMIT_HELLO_PER_IP_PER_MINUTE=0 GORC_DB_PATH=/tmp/gorc-loadtest.db server/build/install/server/bin/server &
./gradlew :server:loadTest -Purl=ws://127.0.0.1:21880/v1/signal -Pconnections=10000 -PholdSeconds=60 -Pramp=100
```

方法与结果见 [docs/reports/B2-信令服务与设备身份.md](../docs/reports/B2-信令服务与设备身份.md)。
