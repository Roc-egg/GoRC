# 自托管部署

Go远程的服务端由两部分组成（架构见 [docs/02-architecture.md §7](../docs/02-architecture.md)）：

| 组件 | 作用 | 端口 |
|---|---|---|
| 信令服务 `server/`（Kotlin/Ktor） | 设备登记、在线查询、握手消息转发、签发临时 TURN 凭据 | TCP 21880（前置 TLS 反代对外 443）；指标 21881 仅内网 |
| TURN 中继（coturn） | P2P 打洞失败时转发加密媒体与数据 | UDP/TCP 3478，TLS 5349，UDP 49160–49200 |

服务端看不到画面、输入和剪贴板内容：信令只转发加密握手，中继只转发 DTLS 密文。

## 快速开始

```bash
./gradlew :server:installDist
cd deploy
cp .env.example .env                       # 填 GORC_TURN_SECRET、GORC_TURN_URLS、GORC_STUN_URLS
cp turnserver.conf.example turnserver.conf # 填 external-ip、realm、证书与同一个 secret
docker compose up -d
curl http://localhost:21880/healthz        # 返回 ok
```

客户端在“设置 → 网络”里填写信令服务器地址；中继地址由信令服务下发，也可在客户端手动填写。

## 只自建中继（继续使用官方信令）

官方公共服务器默认可用（ADR-020）。如果只想让中继流量走自己的服务器：

```bash
cd deploy
cp turnserver.conf.example turnserver.conf   # 按文件内“方式 B”改为静态长期凭据（lt-cred-mech + user=）
docker compose up -d turn                    # 只启动 coturn
```

然后在客户端“设置 → 网络 → 中继服务器”填写 `turn:<你的域名或IP>:3478`、用户名和密码。双方中有一方配置了自建中继即可使用它；中继只能看到密文。

## 信令服务配置（环境变量）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `GORC_PORT` | `21880` | 信令端口（`/healthz`、`/v1/info`、`/v1/signal`） |
| `GORC_DB_PATH` | `gorc-signal.db`（镜像中 `/data/gorc-signal.db`） | SQLite 设备登记库；丢失后所有设备会被分配新设备码，请备份或放在卷里 |
| `GORC_TURN_SECRET` | 空 | 与 coturn `static-auth-secret` 相同；为空时不下发 TURN |
| `GORC_TURN_URLS` | 空 | 下发的 TURN 地址，逗号分隔；配置了地址却没有 secret 时启动日志会告警 |
| `GORC_STUN_URLS` | 空 | 下发的 STUN 地址，逗号分隔 |
| `GORC_TURN_TTL_SECONDS` | `86400` | 临时 TURN 凭据有效期 |
| `GORC_TRUST_PROXY` | `false` | 部署在可信反向代理之后时设为 `true`，按 `X-Forwarded-For` 识别来源 IP（用于每 IP 限流）；直接暴露时保持 `false`，否则可被伪造 |
| `GORC_HEARTBEAT_SECONDS` | `25` | 下发给客户端的心跳间隔；空闲超过两倍即断开 |
| `GORC_AUTH_TIMEOUT_MS` | `10000` | 连接后完成认证的时限 |
| `GORC_METRICS_HOST` | `127.0.0.1`（镜像中 `0.0.0.0`） | Prometheus 指标绑定地址 |
| `GORC_METRICS_PORT` | `21881` | 指标端口，`0` 为关闭；只给内网，不要经反向代理对外 |
| `GORC_LIMIT_HELLO_PER_IP_PER_MINUTE` | `10` | 每个来源 IP 每分钟可建立的连接数；`0` 为不限，只用于压测 |

反向代理（Nginx/Caddy）要转发 WebSocket 升级并**保留原始 `Host` 头**：客户端的认证签名绑定它连接时使用的主机名（docs/03 §5.1）。

## 压测

```bash
./gradlew :server:installDist
GORC_LIMIT_HELLO_PER_IP_PER_MINUTE=0 GORC_DB_PATH=/tmp/gorc-loadtest.db server/build/install/server/bin/server &
./gradlew :server:loadTest -Purl=ws://127.0.0.1:21880/v1/signal -Pconnections=10000 -PholdSeconds=60 -Pramp=100
```

方法与结果见 [docs/reports/B2-信令服务与设备身份.md](../docs/reports/B2-信令服务与设备身份.md)。
