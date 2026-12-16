# 自托管部署

Go远程的服务端由两部分组成（架构见 [docs/02-architecture.md §7](../docs/02-architecture.md)）：

| 组件 | 作用 | 端口 |
|---|---|---|
| 信令服务 `server/`（Kotlin/Ktor） | 设备登记、在线查询、握手消息转发、签发临时 TURN 凭据 | TCP 21880（前置 TLS 反代对外 443） |
| TURN 中继（coturn） | P2P 打洞失败时转发加密媒体与数据 | UDP/TCP 3478，TLS 5349，UDP 49160–49200 |

服务端看不到画面、输入和剪贴板内容：信令只转发加密握手，中继只转发 DTLS 密文。

## 快速开始

```bash
./gradlew :server:installDist
cd deploy
cp .env.example .env                       # 填 GORC_TURN_SECRET 与 GORC_TURN_URLS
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

> 当前信令服务只实现了 `/healthz` 与 `/v1/info`，设备登记与转发在批次 B2 完成（[docs/06-delivery-plan.md](../docs/06-delivery-plan.md)）。
