# 协议与安全设计

文档状态：协议 v1 草案（B0），B3 完成跨平台测试向量后冻结
更新日期：2026-12-24
关键决策：ADR-007（身份模型）、ADR-008（E2EE）、ADR-011（数据通道）、ADR-017（密码学实现）、ADR-027（信任设备）
代码：`core/protocol`（消息定义与编解码）、`core/crypto`（口令规则、安全码、原语接口）

## 1. 安全目标与威胁模型

### 1.1 保护对象

画面、声音、键鼠/触控输入、剪贴板、文件；访问密码；设备身份私钥；双方的 IP 地址（强制中继模式下）。

### 1.2 攻击者与结论

| 攻击者 | 能力 | 设计保证 |
|---|---|---|
| 网络窃听者 | 读取所有流量 | 只能看到 DTLS/SRTP/SCTP 密文与可公开的 SPAKE2+ 消息 |
| 主动中间人（含被攻破或恶意的信令服务器、第三方公共服务器及其上的任何人） | 篡改、伪造、重放信令 | 不知道密码就无法完成 SPAKE2+；无法替换 DTLS 指纹（SDP 已认证）；最多造成拒绝服务 |
| 恶意 TURN 中继 | 转发、丢弃、篡改中继流量 | 只见密文；篡改导致 DTLS/SRTP 认证失败 |
| 在线猜密码者 | 反复发起连接 | 每次猜测都要完整跑一次 SPAKE2+；被控端锁定 + 服务端限速 + 临时密码轮换（§7） |
| 窃取服务器数据库者 | 拿到设备码与公钥 | 不含任何密码材料与会话内容 |
| 社会工程（电信诈骗） | 诱骗用户报出设备码与密码 | 产品层防护：首次连接防诈提醒、常驻被控浮条、一键断开（docs/01 §8.4） |
| 被控端本机恶意软件 | 读取进程内存 | 不在保护范围；固定密码只保存验证值，降低泄露后果 |

### 1.3 非目标

- 不隐藏“谁在什么时候连接了谁”这类元数据对信令服务器的可见性（可通过自托管或仅局域网模式规避）。
- 不防御已经控制了任一端操作系统的攻击者。

## 2. 协议版本与兼容

- 协议主版本 `ProtocolVersion.CURRENT = 1`，出现在 `hello`、`connect` 中；主版本不同直接拒绝（`protocol_unsupported`）。
- 同一主版本内只允许：追加 JSON 字段（接收端 `ignoreUnknownKeys`）、追加消息类型（未知 `type` 记录日志后忽略）、在二进制帧末尾追加字段（§9.3）。
- 字段改名、改语义、删字段、改二进制既有布局，都必须升主版本。

## 3. 密码学原语

| 用途 | 算法 | 原生端 | Web 端 |
|---|---|---|---|
| 设备身份签名 | Ed25519 | OpenSSL 3.5（B2 ✅） | `@noble/curves` ed25519（最低支持的浏览器没有 WebCrypto Ed25519；B2 ✅） |
| 口令认证 | SPAKE2+（RFC 9383）P-256 / SHA-256 / HKDF-SHA256 / HMAC-SHA256 | OpenSSL EC 点运算 | `@noble/curves` p256 |
| 口令派生 | Argon2id（m = 19456 KiB，t = 2，p = 1，输出 80 字节） | OpenSSL 3.5 `ARGON2ID` | `@noble/hashes` argon2id |
| 密钥派生 | HKDF-SHA256（RFC 5869） | OpenSSL | `@noble/hashes` hkdf（B8 ✅） |
| 握手后消息加密 | AES-256-GCM | OpenSSL | `@noble/ciphers` gcm（B8 ✅） |
| 媒体与数据通道 | DTLS 1.2（ECDHE-ECDSA-AES128-GCM-SHA256 等）+ SRTP AEAD_AES_128_GCM | libdatachannel + OpenSSL | 浏览器 |
| 随机数 | 操作系统 CSPRNG | `RAND_bytes`（B2 ✅） | `crypto.getRandomValues`（B2 ✅） |

Kotlin 只通过 `CryptoProvider` 调用上述原语；任何人不得在 Kotlin 中自行实现密码算法（ADR-017）。

Web 端不用 WebCrypto：`CryptoProvider` 是同步接口，WebCrypto 只有 Promise，Kotlin/Wasm 在浏览器主线程上不能等待。`@noble/ciphers` 经 Cure53 审计（v1.0.0，2024-09）；它的 AES 用查表实现，理论上有缓存计时侧信道，能利用的只有同一页面里的脚本，而那样的脚本本来就能直接读到会话密钥。Web 实现与原生引擎用同一组已知答案向量测试（`NobleCryptoProviderTest`，在 Node.js 中运行）。

编码约定：二进制字段在 JSON 中一律用 **base64url 无填充**；EC 点用 SEC1 非压缩格式（65 字节）；整数长度前缀为 8 字节小端（与 RFC 9383 一致）。

## 4. 设备身份与设备码

### 4.1 身份密钥

- 首次启动生成 Ed25519 密钥对（`platformIdentityKeyStore`，B2）。私钥以 32 字节种子（RFC 8032）存在安全存储条目 `identity.ed25519` 中，每次签名时读出、用完清零，不在内存常驻；“重置设备身份”即删除该条目。安全存储（`core:storage` 的 `SecretStore`，B1 实现）：
  - Android：AndroidKeyStore 中不可导出的 AES-256-GCM 包装密钥加密，附加认证数据绑定条目名；
  - iOS：Keychain（`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`）；
  - macOS：登录钥匙串（经原生引擎）。不用 data protection 钥匙串，因为它要求带钥匙串访问组权限的签名，开发构建与未公证构建都没有；登录钥匙串由用户登录密码保护、不经 iCloud 同步。只有写入条目的那一版应用能直接读，应用内更新时由旧版本经标准输入交给新版本重新写入（ADR-039）；
  - Windows：DPAPI（当前用户，经原生引擎），条目名作为附加熵，密文存应用数据目录；
  - Linux：libsecret（GNOME 钥匙环等，经原生引擎）；没有钥匙环服务或锁着时报告不可用，不退回明文文件。Wayland 共享屏幕的授权凭据不是密钥，另存在应用数据目录、只有本人可读（ADR-036）；
  - HarmonyOS：Asset Store Kit（经原生引擎，设备首次解锁后可访问）；
  - Web：不可导出的 WebCrypto `CryptoKey`（IndexedDB）加密，密文也存 IndexedDB。
- 身份指纹 = SHA-256(公钥) 的前 8 字节十六进制，用于 mDNS 广播与日志（不暴露完整公钥）。
- “重置设备身份”会生成新密钥、换新设备码，并清除所有信任关系。

### 4.2 设备码

- 9 位十进制：8 位随机主体（首位 1–9）+ 1 位 Luhn 校验位；格式上允许 9–12 位以便扩容。实现：`DeviceId`。
- 由信令服务器在设备首次登记时分配，并与身份公钥一对一绑定；同一公钥重新登记得到同一设备码。用公共服务器牵线时没有谁来分配，由身份公钥算出 12 位（§5.4）。
- 设备码只用于寻址，**不是秘密**，也不参与认证。

## 5. 信令协议

### 5.1 连接与认证

传输：`wss://<服务器>/v1/signal`，每条 WebSocket 文本帧一条 `SignalMessage` JSON（`type` 区分）。

```text
客户端                                     信令服务器
  │── hello {protocol, publicKey, platform, appVersion, deviceId?} ──▶│
  │◀── challenge {nonce(32B), serverTime} ─────────────────────────────│
  │── auth {signature} ─────────────────────────────────────────────▶│  验证 Ed25519 签名
  │◀── welcome {deviceId, iceServers[], heartbeatSeconds} ────────────│  新公钥分配设备码
```

签名内容：`"GoRC-signal-auth-v1" ‖ 0x00 ‖ 服务器主机名（UTF-8） ‖ 0x00 ‖ nonce ‖ publicKey`。包含主机名，防止把一台服务器的挑战转发给另一台。

- 主机名的取法两端一致：客户端用信令地址 URL 的主机部分；服务器用 WebSocket 升级请求的 `Host` 头。两边都去掉端口、IPv6 字面量去掉方括号、转小写（例如 `wss://Signal.Example.com:443/v1/signal` → `signal.example.com`，`ws://[::1]:21880/v1/signal` → `::1`）。服务器取 `Host` 头而不是自己配置的名字：攻击者把 A 服务器的挑战转发到 B 服务器时，B 看到的 `Host` 与客户端签名时用的不同，签名验证失败。反向代理必须保留原始 `Host` 头。
- `nonce` 为 32 字节随机数；`serverTime` 为服务器当前时间（Unix 毫秒），供客户端估计时钟偏差。
- 服务器用 JDK 的 Ed25519 验证签名；验证失败回 `auth_failed` 并断开。

地址规则（`SignalUrl`）：

- 设置里填服务器根地址（如 `wss://signal.example.com`），客户端在路径后拼 `/v1/signal`（已以它结尾则不重复，反向代理的子路径保留）。不接受带用户名、查询参数或片段的地址。
- `wss://`：任何主机。
- `ws://`（明文）：只允许回环（`127.0.0.0/8`、`localhost`、`::1`）、私有网段（`10/8`、`172.16/12`、`192.168/16`、`100.64/10`）、链路本地（`169.254/16`、`fe80::/10`）、IPv6 唯一本地地址（`fc00::/7`）与 `.local` 主机，供局域网自建与调试；明文信令会暴露设备码与公钥等元数据，指向公网地址时客户端直接拒绝。
- 平台层相应放开本地明文：Android 网络安全配置允许明文、由上述规则在应用代码中把关；iOS 设置 `NSAllowsLocalNetworking`；鸿蒙 stage 模型默认不拦截明文。

客户端的超时、心跳与重连见 docs/02 §6.1：连接与认证各 10 秒；心跳周期按 `welcome`，两个周期没收到任何消息即重连；重连退避 1 s 起、60 s 封顶并加抖动。

### 5.2 消息表（`SignalMessage`）

| type | 方向 | 字段 | 说明 |
|---|---|---|---|
| `hello` | C→S | protocol, publicKey, platform, appVersion, deviceId? | 第一条消息 |
| `challenge` | S→C | nonce, serverTime | |
| `auth` | C→S | signature | |
| `welcome` | S→C | deviceId, iceServers, heartbeatSeconds | iceServers 含临时 TURN 凭据 |
| `lookup` | C→S | requestId, deviceId | 查询在线 |
| `presence` | S→C | requestId, deviceId, online, publicKey? | 在线时返回登记公钥 |
| `relay` | 双向 | to / from, payload | 服务器用已认证身份覆盖 `from`；payload 为 `PeerMessage` JSON 的 UTF-8 字节的 base64url |
| `ping` / `pong` | 双向 | timestamp | 心跳，默认 25 秒 |
| `error` | S→C | code, message, requestId? | 错误码见 `SignalErrorCode` |

### 5.3 限制

| 项 | 限制 |
|---|---|
| 单条消息 | 64 KiB |
| `hello` | 每 IP 每分钟 10 次 |
| `lookup` | 每连接每分钟 60 次 |
| `relay` | 每连接每秒 50 条 |
| 指向同一目标设备的 `connect` | 每分钟 30 次（所有来源合计），配合 §7 被控端锁定 |
| 未认证连接 | 10 秒内未完成认证即断开 |
| 空闲连接 | 超过 2 × `heartbeatSeconds`（默认 50 秒）未收到任何消息即断开 |

实现说明（B2）：

- 单条消息：relay 的 `payload` 解码后超过 64 KiB 回 `payload_too_large`；WebSocket 帧超过 128 KiB（64 KiB 负载 base64url 后约 86 KiB，再加 JSON 外壳）直接断开连接。
- `hello` 按来源 IP 计数，计数窗口从第一次请求开始，不与整分钟对齐。只有在 `GORC_TRUST_PROXY=true`（部署在可信反向代理之后）时才取 `X-Forwarded-For`，否则客户端可伪造来源 IP 绕过限流。
- “指向同一目标设备的 `connect`”的近似：服务器不解析 relay 负载，看不到 `connect`。把“来源→目标在 60 秒内没有转发过”的一次 relay 视为一次新会话尝试，按目标设备每分钟计数（上限 30）；同一会话内后续的握手消息与 ICE 候选不再计数，换不同来源设备轮番尝试仍受每目标总量限制。被控端本地的锁定策略（§7）是第二道防线。
- 投递给目标的消息在服务器上排队（每连接 256 条），目标长时间不读导致队列满时，发送方收到 `internal`（目标设备暂时无法接收），不会阻塞服务器或其他连接。
- 超限一律回 `rate_limited`；`lookup` 的错误带上对应的 `requestId`。认证后再发 `hello`/`auth` 或只该由服务器发出的消息回 `bad_request`；同一主版本内不认识的 `type` 忽略（§2）。

### 5.4 经第三方公共服务器牵线（ADR-040）

公共 MQTT 服务器（MQTT 3.1.1，WSS，子协议 `mqtt`）谁都能连、谁都能订阅，还可能允许订阅全部主题，所以主题名与内容都不能让它看懂，来源也不能靠它担保。

**设备码**：`d = SHA-256("GoRC-public-code-v1" ‖ 0x00 ‖ 身份公钥)`，取前 8 字节为大端整数 n，主体为 `10^10 + n mod (9·10^10)`（11 位），再加 Luhn 校验位，共 12 位。用满 12 位是因为 9 位只有九千万个，几万台设备就会撞号。

**信箱**：每台可以被控的设备有一个由设备码决定的信箱，每次运行另有一个随机的收信地址。

```text
K     = Argon2id(设备码的 12 个 ASCII 数字, salt="GoRC-public-mailbox-v1", m=19456 KiB, t=2, p=1, len=32)
主题名 = base64url(HKDF(ikm=K, salt=空, info="topic", 16))
密钥   = HKDF(ikm=K, salt=空, info="box", 32)
收信地址：主题名为 16 字节随机数的 base64url，密钥为 32 字节随机数
```

**信封**（一条 MQTT PUBLISH 的内容，QoS 0，不留存，上限 64 KiB）：

```text
0x01 ‖ nonce（12 字节随机）‖ AES-256-GCM(密钥, nonce, 身份公钥(32) ‖ 签名(64) ‖ JSON, AAD)
AAD  = "GoRC-public-box-v1" ‖ 0x00 ‖ 主题名
签名 = Ed25519("GoRC-public-msg-v1" ‖ 0x00 ‖ 主题名 ‖ 0x00 ‖ JSON)
```

来源设备码由签名的公钥算出，不写在消息里。解不开、签名不对、版本不同的一律丢弃，不回应。

| type（`PublicMessage`） | 投到 | 字段 | 说明 |
|---|---|---|---|
| `find` | 对方设备码的信箱 | requestId, reply {topic, key} | 问在不在；reply 为自己的收信地址 |
| `found` | 对方的收信地址 | requestId | 在；应答者的公钥就是签名用的那个，必须能算出所找的设备码 |
| `relay` | 信箱或收信地址 | message（`PeerMessage`）, reply? | 握手与会话消息；投到信箱时带 reply |

收信地址的主题名只接受 16 字节的 base64url，不让对方指使我们往别人的主题发消息。

**本机限流**（没有服务器代劳）：每分钟最多应答 60 次 `find`、接受 30 次 `connect`；口令锁定（§7）照旧。

安全性质：

- 服务器与旁观者看得到 IP、时间与消息大小，看不到设备码、公钥、设备名称与握手内容。把主题名对应回设备码要把 9·10^10 个号码都算一遍 Argon2id，单核约需百年。
- 知道设备码的人能算出信箱，因而读得到发给这台设备的 `find` 与握手消息（与信令服务器看得到的相同），也能发消息干扰；没有口令或信任关系就完成不了 §6 的握手，也解不开 Sealed 消息。
- 设备码只有 12 位，有人愿意花大量算力就能造出一个算出同样设备码的密钥，冒充这台设备应答。他仍然不知道口令：每次应答只能猜一次，信任的设备则因公钥不符连不上。所以经公共服务器时，设备码只用来找人，不能当作对方身份的证明；要确认身份请核对安全码（§6.5）。

## 6. 连接握手

### 6.1 总览

```text
主控端 C（SPAKE2+ 证明方）              经信令 relay 或局域网 WS              被控端 S（验证方）
  │── connect {sessionId, protocol, controller, method=password, permanent, requested} ▶│
  │◀────────────────────────────────── pake-params {salt, kdf} ──────────────────────│
  │   (w0, w1) ← Argon2id(密码, salt)                                                  │
  │── pake-share {shareP = X} ───────────────────────────────────────────────────────▶│
  │◀──────────────────── pake-reply {controlled, shareV = Y, confirmV} ──────────────│
  │   验证 confirmV                                                                    │
  │── pake-confirm {confirmP} ───────────────────────────────────────────────────────▶│ 验证 confirmP
  │════════════════ 以下全部为 sealed（AES-256-GCM，会话密钥）══════════════════════════│
  │── identity-proof ─────────────────────────────────────────────────────────────────▶│
  │◀──────────────────────────────────────────────────────────────── identity-proof ──│
  │                                         （被控端用户点击接受，或按策略自动接受）        │
  │◀───────────────────────────────────────────────────────── accepted {granted} ────│
  │── offer {sdp} ───────────────────────────────────────────────────────────────────▶│
  │◀──────────────────────────────────────────────────────────────── answer {sdp} ────│
  │◀─────────────────────────── candidate × n（双向 Trickle ICE）──────────────────────▶│
  │═══════════════════ ICE → DTLS（校验指纹）→ SRTP 媒体 + SCTP 数据通道 ═════════════════│
```

- `sessionId`：主控端生成的 16 字节随机数（base64url），整个握手共用。
- 任何一步失败或超时，发送 `reject` 并中止；被控端不在认证完成前弹出确认窗口，避免陌生人用错误密码骚扰用户。
- `reject.movedTo`（可选，ADR-032）：用户已经接受，但会话要由被控端的另一个进程接手（iOS 27 以下的广播扩展）。局域网直连时为同一 IP 上的新端口，经服务器时为 0。主控端随即用 `method = trusted` 重连，20 秒内反复试；接手的进程只对刚才那个身份公钥免密、免确认，只认一次，也不存成信任的设备。`reason` 填 `busy`，旧版本按“对方正忙”显示。这条消息是明文，伪造它最多让主控端连到别处并因身份不符而失败。
- 主控端发 offer、被控端答 answer：offer 中的解码能力排序体现主控端偏好，被控端按 `CodecNegotiation` 选定编码。
- 无效份额、identity-proof 验证失败等安全问题回 `reject {not_allowed}`（线上不单独暴露原因），本端按 `SECURITY_VIOLATION` 结束；主控端用户放弃连接时发 `reject {user_declined}`，被控端随即关闭确认窗口。
- 实现（B3）：SPAKE2+、Sealed 与 identity-proof 在 `core:crypto`（`Spake2Plus`、`SealedChannel`、`IdentityProof`，只经 `CryptoProvider` 调用原语）；两端状态机在 `core:session` 的 `ControllerHandshake` / `ControlledEndpoint`，消息由 `PeerHub` 按（来源设备码, sessionId）分发，成功后得到 `SecureSession`。

### 6.2 SPAKE2+ 口令认证

密码套件：`SPAKE2+-P256-SHA256-HKDF-SHA256-HMAC-SHA256`（RFC 9383），常量 M、N 取 RFC 给出的 P-256 值，余因子 h = 1。

**注册（被控端设置密码时，或生成临时密码时）**

```text
salt ← 随机 16 字节
w0s ‖ w1s ← Argon2id(password, salt, m=19456 KiB, t=2, p=1, len=80)   // 各 40 字节
w0 = w0s mod n；w1 = w1s mod n
被控端保存：salt、kdf 参数、w0、L = w1·P        // 不保存密码与 w1
```

密码输入（`AccessPassword`）：去空白、转小写之后恰好 8 位且都在临时密码字符集里的，就是临时密码，按转换后的字节使用；其余是固定密码（ADR-046），去掉首尾空白后按 UTF-8 字节原样使用，`connect` 带 `permanent = true`，被控端据此选验证值。没有设固定密码时回 `bad_password`，同样计入失败次数。

**在线阶段**

```text
C: x ← [0, n)；X = x·P + w0·M                         → shareP = X
S: y ← [0, n)；Y = y·P + w0·N
   Z = y·(X − w0·M)；V = y·L                           → shareV = Y
C: Z = x·(Y − w0·N)；V = w1·(Y − w0·N)

Context    = "GoRC-SPAKE2+-v1" ‖ sessionId（16 字节）
idProver   = 主控端 Ed25519 公钥（32 字节）
idVerifier = 被控端 Ed25519 公钥（32 字节）
TT = len‖Context ‖ len‖idProver ‖ len‖idVerifier ‖ len‖M ‖ len‖N
     ‖ len‖shareP ‖ len‖shareV ‖ len‖Z ‖ len‖V ‖ len‖w0
K_main = SHA-256(TT)
K_confirmP ‖ K_confirmV = HKDF(salt=空, ikm=K_main, info="ConfirmationKeys", 64)
K_shared = HKDF(salt=空, ikm=K_main, info="SharedKey", 32)
confirmV = HMAC(K_confirmV, shareP)；confirmP = HMAC(K_confirmP, shareV)
```

- 收到的点必须校验在曲线上且不是无穷远点，否则中止。
- `confirm` 比较必须常量时间。
- 主控端在发 `pake-share` 之前就需要 `idVerifier`：经服务器时取自 `presence.publicKey`，局域网时取自直连 WebSocket 上被控端的首条消息。即使服务器给了假公钥，转录不一致也会让确认失败。
- 主控端可按（设备码, salt）缓存 Argon2id 结果（只在内存中、会话结束清除）以加速重连。
- 参数由被控端给出，主控端只接受 `algorithm = argon2id`、m ≤ 256 MiB、t ≤ 10、p ≤ 4、salt ≥ 8 字节，防止恶意被控端借此耗尽主控端的内存与时间。

### 6.3 会话密钥与 Sealed 消息

```text
k_c2s = HKDF(ikm=K_shared, salt=sessionId, info="GoRC-v1 sealed c2s", 32)
k_s2c = HKDF(ikm=K_shared, salt=sessionId, info="GoRC-v1 sealed s2c", 32)
nonce = 0x00000000 ‖ seq（u64 大端）                 // 每个方向独立的 seq，从 0 开始
AAD   = "GoRC-sealed-v1" ‖ sessionId ‖ seq（u64 大端）
ciphertext = AES-256-GCM(k_方向, nonce, UTF-8(JSON(SealedBody)), AAD)
```

- 接收端要求 `seq` 严格递增，重复或回退的消息丢弃并中止会话。
- 认证后的第一条 Sealed 消息必须是 `identity-proof`：签名内容 `"GoRC-identity-v1" ‖ 0x00 ‖ SHA-256(TT)`，用各自的 Ed25519 身份私钥签名，对方用 `idProver` / `idVerifier` 验证。SPAKE2+ 只证明对方知道口令，这一步证明对方确实持有所声明的身份密钥。
- 会话结束后立即清零 K_main、K_shared 与方向密钥。

### 6.4 信任设备（ADR-027）

**建立**：口令认证与双方的 `identity-proof` 都通过后，被控端用户可以在确认窗口里勾选“信任此设备”。被控端保存主控端的身份公钥与授权范围，并在 `accepted` 里回 `trusted = true`；主控端据此保存被控端的身份公钥、设备码与局域网地址。`accepted` 是加密的，网络上的攻击者无法伪造或撤销信任关系。

关闭“被控时需要我确认”时没有确认窗口，用户可以在会话**结束后**选择信任刚才的设备（ADR-029）：被控端在会话中记下对方已经验证过的身份公钥与授权范围，用户点头后才写入信任关系。有被控会话时拒绝这个操作，否则对方能用自己的键鼠点到它。这次会话已经结束，主控端收不到通知，所以主控端对用口令连上过的设备都保存公钥（标为未确认），下次先试免密，收到 `not_trusted` 再询问密码；免密成功或 `trusted = true` 后标为已确认。未确认的局域网设备不保存它自报的设备码。

**信任是单向的**：B 信任 A 控制自己，不代表 B 可以免密控制 A；反过来要在 A 上再确认一次。

**免密连接**（`method = trusted`）：

```text
C → S: connect {method=trusted, controller, requested, ephemeral = eC}
S → C: trust-reply {controlled, ephemeral = eS, signature = Sign_S("GoRC-trust-v1 controlled" ‖ 0x00 ‖ H)}
C → S: trust-confirm {signature = Sign_C("GoRC-trust-v1 controller" ‖ 0x00 ‖ H)}

转录 = "GoRC-trust-v1" ‖ sessionId（16 字节）‖ 主控端身份公钥（32）‖ 被控端身份公钥（32）‖ eC（65）‖ eS（65）
H = SHA-256(转录)
K_shared = HKDF(ikm = ECDH(eC, eS) 的 x 坐标（32 字节）, salt = H, info = "GoRC-v1 trusted", 32)
```

- eC、eS 是每次连接新生成的 P-256 公钥，用完即清零（前向保密）；它们也保证两边的签名都不能重放，不需要另外的随机数。转录各项长度固定，拼接没有歧义。
- 两边的签名用不同的标签，一方的签名不能反射回去当作另一方的。
- 主控端先按**自己保存的**被控端公钥验证 `trust-reply`，通过后才签名；`lan-hello`、`presence` 给出的公钥与保存的不一致时不走免密连接。验签失败、临时公钥无效按 `SECURITY_VIOLATION` 处理。
- 被控端没有信任该公钥时回 `reject {not_trusted}`，主控端改为询问临时密码。这条拒绝没有经过认证，主控端不因此改动保存的信任；只有口令连接成功、`accepted` 里 `trusted = false` 时才改为未确认。
- 之后与 §6.3 相同：转录哈希 H 代替 SHA-256(TT)，双方仍要交换 `identity-proof`（同时确认会话密钥一致）。
- 不涉及口令，所以不计入 §7 的口令失败次数，口令锁定期间信任的设备仍可连接。
- 任何人拿着某台设备的公钥都能从 `not_trusted` 看出它是否被信任，但冒充不了它；身份公钥只经信令服务器与局域网 `lan-hello` 出现，这一点接受。

**授权范围**：被控端记住用户看过的权限（申请过的）与其中同意的。“被控时需要我确认”已关闭时（§8）不弹窗口，用户看过但没有同意的权限仍不授予；这样的连接没有经过用户，不改动记住的授权范围。关闭确认期间也不会自动建立新的信任：临时密码只用一次，不能因此换来以后一直免密，要由用户在会话结束后另外点头。

### 6.5 安全码

`SafetyNumber.format(SHA-256(SafetyNumber.transcript(公钥A, 公钥B)))`，得到 6 组 4 位数字（约 80 位）。显示在被控端确认窗口与会话信息中；建立信任前提示双方核对。

### 6.6 SDP 认证与 DTLS 指纹绑定

1. SDP 只在 Sealed 消息中传输，因此其中的 `a=fingerprint:sha-256 …` 已被会话密钥认证。
2. DTLS 握手时引擎（libdatachannel / 浏览器）按 SDP 指纹校验对方证书，指纹不符直接失败。
3. 原生端在连接后再调用 `RtcPeer.remoteFingerprint()` 与已认证 SDP 中的指纹比对，不一致按 `SECURITY_VIOLATION` 中止，且不自动重试。浏览器拿不到对方证书（`getRemoteCertificates` 并非各浏览器都有），但 JSEP 要求浏览器按远端描述里的指纹校验 DTLS 证书、不符就建不起连接，所以 Web 端连上后返回远端描述里的指纹，安全性由第 1、2 条保证。
4. 每次会话生成一次性 DTLS 证书（ECDSA P-256），不复用；断线重连时新的一代连接重新生成（§6.7）。

结论：DTLS-SRTP（媒体）与 DTLS-SCTP（数据通道）的密钥只在两端之间协商，信令服务器与中继都无法解密，即端到端加密。

### 6.7 断线重连（ADR-025）

- 媒体连接中断后，主控端在同一加密会话里重建一条 WebRTC 连接，不重新握手、被控端不再确认。
- `offer`、`answer`、`candidate` 带 `generation`（第一次为 0，每重建一次加 1；缺省按 0）。被控端收到比当前更新一代的 offer 时关闭旧连接、建新连接并答复同一代的 answer；主控端只接受当前这一代的 answer；双方只把当前这一代的候选交给引擎。
- 每一代都按 §6.6 核对 DTLS 指纹。重连次数、间隔与超时见 docs/02 §5.2。

### 6.8 走中继时换到直连（ADR-033）

1. 被控端在 `caps` 里声明 `switchesLink`。没有声明的是旧版本（会把第二个 offer 当成断线重连），或打开了“强制中继”，主控端都不去试；主控端自己打开了“强制中继”时也不试。
2. 主控端发 `offer{generation, direct: true}`，代数接着已用过的最大值往后编（与断线重连共用编号，没有成功的尝试也占一个）。被控端并行建一条新连接并答复，正在用的连接不动；双方都只给它配 STUN，连得上就说明直连通了。
3. 双方按 §6.6 核对指纹，不一致按安全违规结束会话。被控端核对后就在新连接上接收输入（授权规则与 §8 相同）。
4. 主控端等操作停顿后，在新连接的 `gorc-control` 上发 `switch-link`，随后像新连接刚打开时一样发 `caps`、`quality`。从这时起输入只走新连接；被控端收到后把采集与光标移过来，关闭旧连接。
5. 10 秒内没有连上就放弃，双方各自关闭，不影响正在用的连接。

## 7. 访问密码与防暴力破解

| 项 | 规则（实现：`AccessPassword`、`LockoutPolicy`） |
|---|---|
| 临时密码 | 8 位，字符集 `23456789abcdefghjkmnpqrstuvwxyz`（31 个，去掉 0/o/1/l/i），约 39.6 位熵；拒绝采样生成 |
| 临时密码轮换 | 默认每次会话结束后更换；可选每天 / 手动；全局失败触发阈值时强制更换 |
| 固定密码 | ≥ 8 位、只用英文字母、数字与符号、不少于 4 种不同字符；不能是纯数字、不能长得像临时密码、不能是常见词加数字；只保存 SPAKE2+ 验证值。被控期间不能设置、更改、移除（ADR-046） |
| 单来源锁定 | 同一主控端公钥连续失败 5 次后锁定 30 秒，之后每次翻倍，上限 1 小时；成功清零。被控端发出 `pake-reply` 即记一次失败（对方拿到 confirmV 就能判断这次猜测是否正确，不发 `pake-confirm` 也必须计数），`confirmP` 校验通过才清零 |
| 全局锁定 | 10 分钟内所有来源累计失败 ≥ 20 次：临时密码立即更换，口令认证暂停 10 分钟，并在首页说明；一天之内再触发就翻倍，上限 6 小时。信任设备不受影响。只在内存里，重启清零 |
| 服务端限速 | 指向同一设备的 `connect` 每分钟 ≤ 30 次（§5.3） |

攻击者更换公钥可以绕过单来源锁定，所以真正的上限由全局锁定与服务端限速保证：持续猜测时每天不到两百次，8 位临时密码在轮换周期内不可能被猜中，固定密码要靠设置时的要求挡住最常见的那些。

## 8. 权限模型与被控端确认

- 权限（`SessionPermission`）：`view`（除只传文件的会话外必选）、`control`、`clipboard`、`file`、`audio`、`system`。主控端在 `connect.requested` 中申请，被控端在确认窗口中勾选，最终结果在 `accepted.granted` 中返回；会话中可经 `permissions` 控制消息收回。
- **确认**：默认每次连接都要被控端用户点击接受。用固定密码连接的例外：电脑的主人设它就是为了没人在旁边时也能连（ADR-046）。设置“被控时需要我确认”关闭后，通过认证（临时密码或信任的设备，§6.2、§6.4）与 `identity-proof` 的连接直接接受，授予申请的权限，信任的设备除去用户当时没有同意的（ADR-027）。此时临时密码是唯一的门槛，靠 §7 的长度、每次会话后更换与限速保证猜不中，但防不住用户把它告诉骗子，所以默认开启，设置页写明后果。跳过确认不影响被控浮条与一键断开。
- **授权只在被控端执行**：被控端收到未授权的输入帧、剪贴板或文件数据时直接丢弃，不依赖主控端自觉。
- 平台能力不支持的权限（如 iOS 被控的 `control`）在 `accepted` 中自动剔除，主控端据此显示“仅查看”。
- **只传文件**（ADR-042）：只申请 `file`、不带 `view`。被控端不采集屏幕、不接受键鼠与剪贴板，也不弹系统的共享窗口、不盖隐私屏、断开后不锁屏；确认窗口写明只是传文件。被控端不支持文件时拒绝。旧版本会补上 `view`，主控端照样只用文件。
- 主控端选“仅查看”时只申请 `view`；对方的平台本来就不接受操作（iOS、鸿蒙）时申请 `view` 与 `file`。局域网里按 `lan-hello` 报的平台判断：它未经认证，但只影响本机申请什么，给不给仍由对方决定。
- 同一时间只允许一个主控端控制（V1）；第二个请求收到 `reject {busy}`。

## 9. 数据通道协议

### 9.1 通道列表（`DataChannelSpec`）

全部 `negotiated = true`，固定 stream id，建链后立即可用。

| 标签 | stream id | 可靠性 | 格式 | 方向 | 内容 |
|---|---|---|---|---|---|
| `gorc-control` | 0 | 可靠有序 | JSON | 双向 | 能力、画质、显示器、时钟对齐、编码状态、权限 |
| `gorc-input` | 1 | 可靠有序 | 实时二进制 | C→S | 按钮、按键、滚轮、文本、触控按下/抬起 |
| `gorc-pointer` | 2 | 不可靠无序（不重传） | 实时二进制 | C→S | 指针移动、触控移动 |
| `gorc-cursor` | 3 | 不可靠无序（不重传） | 实时二进制 | S→C | 光标位置与形状编号 |
| `gorc-aux` | 4 | 可靠有序 | 分块二进制 | 双向 | 光标形状、剪贴板 |
| `gorc-file` | 5 | 可靠有序 | 文本为 JSON，二进制为数据块 | 双向 | 浏览与传输文件（§9.5）；对方在 `caps` 里声明 `files` 后才发 |

视频走 RTP 媒体轨（H.265/H.264，payload type 动态协商），声音走 Opus 音频轨（ADR-045），只有会话授予 `audio` 时 offer 里才有。

### 9.2 控制消息（`ControlMessage`，JSON）

| type | 方向 | 字段 |
|---|---|---|
| `caps` | 双向，通道打开后各发一次 | platform, encoders[], decoders[], displays[], displayRefreshRate?, drawsCursor, switchesLink, files（能收发文件，§9.5）, clipboardImages（能收剪贴板图片，§9.4）, clipboardFiles（能经剪贴板收发文件，§9.5） |
| `quality` | C→S | mode（auto/smooth/original）, maxFps（0 = 跟随屏幕）, codec（auto/h265/h264） |
| `displays` | S→C | displays[], active |
| `select-display` | C→S | index |
| `clock-ping` / `clock-pong` | C→S / S→C | t0 / t0, t1, t2（各自引擎单调时钟的微秒数） |
| `video-state` | S→C | codec, width, height, fps, bitrateKbps |
| `stream-stats` | S→C，推流时每秒一次 | encodedFps, encodeMicros?（采集到编码完成的中位数）, hardware?, encoder?（编码器名称）, availableKbps?, lossPermille?；只供统计显示，旧版本忽略 |
| `capture-state` | S→C，通道打开时一次、变化时再发 | state（streaming / permission-required / unsupported / failed） |
| `input-state` | S→C，授予 control 时，通道打开后一次、变化时再发 | obstacle（none / elevated-window / secure-desktop / unresponsive）：注入的键鼠眼下为什么不起作用；旧版本忽略 |
| `switch-link` | C→S，在并行建好的直连上发 | 无；之后画面与输入走这条连接（§6.8） |
| `privacy-state` | S→C，通道打开时一次、变化时再发 | available（本机主人在设置里打开了隐私屏）, active（现在盖着） |
| `privacy-screen` | C→S | on；主控端临时撤掉、再盖上。没有授予 control，或 available 为 false 时忽略 |
| `clipboard-files` | S→C，对方声明了 `clipboardFiles` 时，剪贴板变成不经 `gorc-aux` 同步的内容后发 | copy（这次复制的编号）, items, name, bytes?：复制了几项文件、第一项的名字与总大小（算不完时没有）；items 为 0 表示是别的内容。主控端据此显示“拿到本机”，也知道对方的剪贴板比本机的新 |
| `audio` | C→S | on：要不要被控端的声音（ADR-045）。通道打开后发一次、变化时再发；没有授予 `audio` 时忽略 |
| `audio-state` | S→C，收到 `audio` 后与变化时 | state（playing / off / permission-required / unsupported / failed） |
| `permissions` | S→C | granted[] |

实现状态（ADR-023）：`caps`、`quality`、`video-state` 已实现——`caps` 目前只填 platform、主控端的 displayRefreshRate 与 drawsCursor（编码能力列表在接入 H.265 时填写，现在两端都只有 H.264，由 SDP 协商）；`drawsCursor` 为 true 表示主控端在本地绘制被控端的光标（docs/04 §7 光标分离），被控端随即不再把光标画进画面，开始发 `gorc-cursor` 与光标形状，旧版本没有这个字段按 false 处理；被控端收到 `quality` 后按 docs/04 §3.6 调整推流并回 `video-state`。`displays` 与 `select-display` 已实现（docs/04 §7）：列表按“主显示器在前，其余按桌面上从左到右、从上到下”排列，`index` 是在这个列表里的序号，`active` 为正在看的那块；`scale` 为系统缩放倍数（Retina 为 2.0，Windows 按 DPI / 96）；被控端的 `caps.displays` 与第一条 `displays` 内容相同。选择显示器只改变“看哪一块”，仅查看的会话也可以切换。`clock-ping`/`clock-pong` 已实现（见下）；`capture-state` 已实现：被控端没有开始推流（最常见的是 macOS 没有屏幕录制权限）时主控端不再只给一块黑屏，而是在画面区说明原因与对方该怎么做，旧版本被控端不发这条消息、主控端照旧等画面；`permissions` 随权限收回实现。接收端对解析失败或未知 type 的消息整条忽略。

时钟对齐：主控端收到 pong 的时刻记为 t3，偏差 θ = ((t1 − t0) + (t2 − t3)) / 2（被控端时钟 − 主控端时钟），往返 δ = (t3 − t0) − (t2 − t1)；控制通道打开时一次、之后每 2 秒一次，取最近 8 个样本里 δ 最小的。用于把被控端的采集时间戳换算到本地，估计端到端延迟（docs/04 §11）。

- 时间戳都是各自引擎的单调时钟（`gorc_clock_now_us`，微秒），与视频采集时间戳、`abs-capture-time` 同源。
- 被控端收到 ping 当场回 pong（t1 为收到时刻、t2 为发出时刻），主控端收到 pong 当场记 t3，都不经会话层的事件队列，排队时间不算进往返。
- 时间倒退（t3 < t0、t2 < t1）或往返为负的样本丢弃；被控端不发 ping，主控端不回 ping。

### 9.3 实时二进制帧（`RealtimeCodec`）

小端序。帧头 8 字节：

| 偏移 | 长度 | 字段 |
|---|---|---|
| 0 | 1 | type |
| 1 | 1 | flags（v1 未定义，发送 0，接收忽略） |
| 2 | 2 | sequence（u16，通道内递增，回绕） |
| 4 | 4 | timestampMs（发送端单调时钟毫秒的低 32 位） |

负载（坐标均为相对当前显示器的归一化值 0–65535）：

| type | 名称 | 负载布局 | 长度 |
|---|---|---|---|
| 0x01 | PointerMove | u16 x, u16 y, u8 buttons | 5 |
| 0x02 | PointerMoveRelative | i16 dx, i16 dy, u8 buttons | 5 |
| 0x03 | PointerButton | u8 button（0 左 1 右 2 中 3 后退 4 前进）, u8 pressed, u16 x, u16 y | 6 |
| 0x04 | Wheel | i16 deltaX, i16 deltaY（1/120 格） | 4 |
| 0x05 | Key | u16 usage（USB HID 0x07 页）, u8 flags（bit0 按下, bit1 重复）, u8 保留, u16 modifiers | 6 |
| 0x06 | Text | u16 字节数（≤ 1024）, UTF-8 字节 | 2 + n |
| 0x07 | Touch | u8 action（0 按下 1 移动 2 抬起 3 取消）, u8 pointerId, u16 x, u16 y | 6 |
| 0x20 | CursorPosition | u16 x, u16 y, u8 visible, u32 shapeId | 9 |

- `buttons` 位图：bit0 左、bit1 右、bit2 中、bit3 后退、bit4 前进。
- `modifiers` 位图：bit0–7 与 USB HID 启动键盘修饰键字节相同（左 Ctrl/Shift/Alt/Meta，右 Ctrl/Shift/Alt/Meta），bit8 CapsLock、bit9 NumLock。
- 按键使用物理键位（HID usage），被控端按自己的键盘布局解释；输入法上屏文本用 `Text` 发送。
- 接收规则：未知 type 整帧忽略；负载比已知布局长时忽略多出的字节；不可靠通道上 sequence 落后于已处理值（按 16 位回绕比较）的指针帧丢弃。
- 滚轮方向：`deltaY > 0` 向上（远离用户）滚，`deltaX > 0` 向右滚（与 Windows `WHEEL_DELTA` 的约定相同）。
- 按钮状态以 `gorc-input` 上的 `PointerButton` 为准：不可靠通道上迟到的 `PointerMove` 可能带着已过时的 `buttons`，被控端注入移动时使用自己按 `PointerButton` 记录的按钮状态，不按该字段重新按下或抬起按钮。
- `CursorPosition`（被控端 → 主控端，只在主控端声明 `drawsCursor` 后发送）：坐标相对主控端正在看的那块显示器，`visible` 为 0 表示光标隐藏或在别的显示器上；`shapeId` 为 0 表示被控端还没取到形状。被控端约 60 次/秒读取光标，位置或形状变了才发，静止时每秒重发一次（不可靠通道可能丢掉最后一个位置）；主控端按 sequence 丢弃乱序的旧位置。
- `Key.modifiers` 是这次按键之后的修饰键状态；主控端失去焦点或会话结束时补发所有按着的键的抬起，被控端在会话结束时再调用一次全部抬起（`gorc_input_reset`），两端都不留“卡住”的键。

### 9.4 `gorc-aux` 分块格式

```text
u8  kind        1 = 光标形状，2 = 剪贴板文本，3 = 剪贴板图片（PNG 或 JPEG），4 = 剪贴板收到多少
u8  flags       bit0 = 最后一块
u16 保留
u32 transferId  同一次传输的各块相同
u32 totalLength 整个对象的字节数（≤ 16 MiB）
...             本块数据（≤ 16 KiB）
```

- 包名与目录：Kotlin 实现在 `core:protocol` 的 `chunked/`（`AuxCodec`、`AuxAssembler`）。不能叫 `aux`：它是 Windows 的保留设备名，带这个目录的仓库在 Windows 上无法检出。
- 接收：通道可靠有序，同一时间每个槽只有一个对象在传；transferId 变化即丢弃这个槽里未完成的旧对象。总长前后不一致、累计超过总长、超过接收方上限或最后一块到达时长度不对，整个对象丢弃。
- 槽：光标形状一个，剪贴板的文本与图片共用一个，两者的块可以交错——发一张大图片时光标照样要变。旧版本只有一个槽，所以对方没有声明 `clipboardImages` 时，一个对象的块要连续发完。

剪贴板文本（kind 2，UTF-8）：

- 只在会话授予 `clipboard` 时双向同步；被控端没有授予时不接收 `gorc-aux` 上的剪贴板数据，主控端也不发送（§8）。
- 只同步会话期间新复制的内容：会话开始时剪贴板里已有的文本不发送（可能是会话前复制的密码）。
- 收到的文本写入本机剪贴板并记为已知，本机轮询读到它时不再发回，两端不会来回弹。
- 单个文本上限 1 MiB（发送端不发、接收端丢弃更大的）；内容不写日志（docs/05 §6）。
- 桌面端用 AWT 系统剪贴板，每 500 ms 问一次引擎剪贴板变了没有，变了才读（问不出来时每次都读，只同步文本）；Android 用系统的变化通知，iOS 先比较 `changeCount` 再读（避免反复弹出“已粘贴”提示）。
- Web 主控端只写不读：`navigator.clipboard.readText()` 要授权，Firefox、Safari 每读一次都弹确认。
- 鸿蒙主控端只写不读：读剪贴板要受限权限或用户点系统“粘贴”控件（docs/02 §3.3），所以只把对方的文本与图片写进本机，不轮询、不发送；本机的文本用软键盘的粘贴经输入通道打给对方。

剪贴板图片（kind 3，ADR-043）：

- 内容是 PNG 或 JPEG 文件的原始字节，由开头几个字节区分，最大 16 MiB。只发给在 `caps` 里声明了 `clipboardImages` 的一方；同步的规则与文本相同（只同步会话期间新复制的、不弹回、不写日志）。
- 剪贴板里同时有文字与图片时只发文字。
- 收到后先读文件头里的宽高，不是这两种格式、读不出宽高或超过 1 亿像素的丢弃，不解码。
- 双方都声明了 `clipboardImages` 时，文本与图片都按窗口发送：每收到一块就回一条 kind 4，内容是 `u32 transferId, u32 收到的字节数`；发送方据此算往返，把在途的量控制在排队延迟的目标以内（与 §9.5 的文件相同）。
- 又复制了别的，没发完的就不再发，新对象的第一块会让对方丢掉它。换了连接后从头重发。

光标形状对象（kind 1，被控端 → 主控端）：

- `u16 width, u16 height, u16 hotX, u16 hotY` + RGBA8 像素（预乘 alpha，按行从上到下，宽高 1–256）；`shapeId` 为对象 SHA-256 的前 4 字节（小端 u32，0 保留表示“没有形状”）。
- 这一类对象的 `transferId` 就是它的 `shapeId`，主控端据此缓存，不必自己计算哈希。
- 像素是被控端显示器的物理像素（Retina 为 2 倍图），主控端按那块显示器的 `scale` 换算成逻辑尺寸再按本机屏幕绘制。
- 每个形状在会话中只发一次，在第一个引用它的 `CursorPosition` 之前发出（两条通道之间不保证先后，主控端收到未知编号时先用默认光标）；两端都按发送顺序缓存最近 32 个，被淘汰的形状再次出现时重发。
- 被控端没有授予剪贴板时也照样发送：被控端不接收 `gorc-aux`，主控端总是接收（只处理光标形状，剪贴板数据只在授予时处理）。

### 9.5 `gorc-file` 文件传输（ADR-041）

只在会话授予 `file` 时使用。双方都在 `caps` 里声明 `files: true` 才能用；被控端没有授予时不声明，也不接收这条通道。

全部由主控端发起，编号 `id` 也都由主控端分配（用偶数，奇数留着以后给被控端用）。被控端发来的请求、主控端没有要过的 `offer`，一律不理。

浏览：

| type | 方向 | 字段 |
|---|---|---|
| `places` | C→S | id：要常用位置与磁盘 |
| `place-list` | S→C | id, places[{kind, name, path, free?}]；kind 为 home / desktop / downloads / documents / pictures / photos（手机的系统相册）/ disk，不认识的按普通文件夹显示 |
| `list` | C→S | id, path, name?：列出 `path`，有 `name` 时列出其中的这个子文件夹 |
| `listing` | S→C | id, path, parent?, entries[{name, folder?, size?, modified?, hidden?}], more?, truncated?, photos?, readOnly?, deletes?：path 为规整后的路径；photos 表示这是系统相册里的位置，只放得下照片与视频、不能新建文件夹，默认新的在前；readOnly 表示什么也放不进来；deletes 为这里能不能删除：`trash` 移到废纸篓（回收站），`forever` 直接删掉，没有时不能删；parent 没有时表示已经到顶；modified 为 Unix 毫秒；hidden 为系统里隐藏的，由主控端决定显不显示 |
| `more` | C→S | id：要这次列表的下一页 |
| `mkdir` | C→S | id, path, name |
| `created` | S→C | id, name：清洗后的名字 |
| `delete` | C→S | id, path, names[]：删除 `path` 里的这几项，文件夹连同里面的一起 |
| `deleted` | S→C | id |
| `failed` | S→C | id, reason |

- 删除不跟着符号链接走，只删链接本身。中途有删不掉的就停下，回 `failed`；前面的已经删了。
- 路径是被控端自己的写法（`D:\资料`、`/Users/…`），主控端只原样送回，不自己拼接。
- 一页最多 256 项，收到 `more` 才发下一页：一次发完几千项会让键鼠排在后面等。一个文件夹最多列 20000 项，超出时 `truncated`。
- 被控端同时最多处理 8 个请求，再多回 `failed{busy}`。主控端不再等结果时（去看别的文件夹、超时）用同一个 id 发 `cancel`，被控端停下，不再占名额。

传输：

| type | 方向 | 字段 |
|---|---|---|
| `fetch` | C→S | id, path, names[], clipboard?：把 `path` 里的这几项发过来；有 `clipboard` 时改为取那一次复制的文件（`clipboard-files` 的 copy），不看 path 与 names |
| `offer` | 发 → 收 | id, name（第一项的名字）, items（选中的有几项）, files, bytes, manifest, into?, clipboard?：`clipboard` 为 true 时放进被控端的剪贴板，不看 into |
| `accept` | 收 → 发 | id, offset：从这里开始发（第一次为 0，续传时为已收到的位置） |
| `ack` | 收 → 发 | id, received：已写入磁盘的位置 |
| `done` | 收 → 发 | id：全部收完并放到了最终位置 |
| `pause` | C→S | id, paused：暂停或继续一批。被控端发出的据此停下；主控端发出的自己会停，被控端只用来显示 |
| `cancel` | 双向 | id, reason |

`reason`：canceled / no-space / read-failed / write-failed / not-found / no-access（系统不允许）/ exists / too-many / busy / invalid / not-media（相册只收照片与视频）；不认识的按 canceled。

- **一批是一条字节流**：开头 `manifest` 字节是清单（JSON 数组 [{path, size, modified?, folder?}]），后面是各文件的内容按清单顺序首尾相接，共 `bytes` 字节（含清单）。`offset`、`received` 都是在这条流里的位置。清单放在流里，几万个文件的清单也受下面的窗口约束，续传时也不用再发。
- 数据块（二进制，小端序）：`u32 id, u64 offset`，之后为数据（≤ 16 KiB）。
- 清单里的 `path` 用 `/` 分隔，传文件夹时带上文件夹名；`folder` 只用于空文件夹。一批最多 50000 项，清单最多 8 MiB，路径最多 32 层；数目、总长与 `offer` 不符，或主控端收到的项不在自己要的名字里，按 invalid 取消。
- 上传时 `into` 是被控端的目标文件夹，由主控端指定；`fetch` 换来的 `offer` 没有 `into`，放在哪里由主控端自己记着。
- 每个方向同一时间只传一批，其余排队；暂停的让出位置，继续时排到队尾。
- 接收方只接受紧接着的数据块（offset 等于已收到的位置），不一致就取消。已收到、还没处理的数据超过 32 MiB 也取消：守规矩的发送方不会超过自己的窗口。
- 文件名由接收方清洗后才使用：去掉路径跳转、控制字符与会让扩展名看着不一样的方向控制符，替换系统不允许的字符和保留设备名，截断过长的名字。
- 先写进目标文件夹里的隐藏临时目录，一个文件（或一个文件夹）收齐后才改名到最终位置，重名时加编号；取消与会话结束时删掉没收齐的。
- **不挤占键鼠与画面**：发送方记下每块的发出时间，收到 `ack` 得到往返时间；比最近见过的最短往返多出来的就是排队时间。排队超过 40 ms 收窄在途的量，不到一半就放宽，范围 32 KiB～8 MiB（`FileWindow`）。
- **经剪贴板收发**（ADR-044）：要双方都声明 `clipboardFiles`（会话授予了 `file` 与 `clipboard`，本机是桌面系统）。
  - 收的一方放进自己的临时文件夹，收齐并写进剪贴板以后才回 `done`，主控端据此发粘贴的按键。
  - 被控端只记得自己公布过的最近一次复制，`fetch` 的编号对不上时回 `cancel{not-found}`。
  - 排在同方向其他批的前面：用户正等着粘贴。
- **续传**：换成新的连接后（断线重连 §6.7、换到直连 §6.8），发送方用同一个 id 再发一次 `offer`，接收方按已写入的位置回 `accept`；已经结束的回 `done` 或 `cancel`。旧连接上最后几条消息可能丢了，所以主控端同时把没有传完的 `fetch`、暂停状态与自己取消过的再说一遍；被控端按 id 认出重复的，不会传两次。浏览请求不重发，直接当作失败，由界面重试。

## 10. 局域网直连协议

实现选型见 ADR-024。

- 发现：mDNS / DNS-SD，服务类型 `_gorc._tcp.local.`，实例名为设备名（桌面取系统的计算机名，Android 取系统的设备名称；重名时由 mDNS 自动改名），端口为直连信令端口（默认 21900，被占用时用系统分配的端口）。被控端在每块局域网网卡（私有 IPv4，排除回环、点对点隧道与常见虚拟网卡）上发布；Android 由系统的 NsdManager 发布。
- 记录 TTL 2 分钟：被控端被强制结束、来不及发 mDNS 告别包时，别人的列表里最多 2 分钟后消失。
- TXT 记录：`v=1`、`id=<设备码，可为空>`、`fp=<身份指纹>`、`p=<平台>`、`n=<设备名>`。身份指纹为身份公钥 SHA-256 的前 8 字节（16 位小写十六进制）。只共享画面、不接受操作的设备（iOS、鸿蒙）带 `i=0`，旧版本不认识这一项，照常连接并由 `accepted` 得知只能看（ADR-031）。连不上的设备（装法不支持共享的 iOS）发布 `v=2`、`c=0`，其余字段相同，没有监听端口，别人的列表里注明；`v=1` 的旧版本会忽略它们，不会当成可以连接的设备（ADR-030）。`v` 不是 1 或 2、`fp` 格式不对的记录忽略。用户可在设置中关闭“允许局域网发现与直连”，同时停止发布与监听（只作主控端的设备也停止发布）。
- 直连信令：`ws://<ip>:<port>/v1/lan`，每帧一条 JSON。被控端在连接建立后先发一条 `lan-hello`：

  ```json
  {"type":"lan-hello","protocol":1,"publicKey":"<Ed25519 公钥 base64url>","name":"客厅 Mac","platform":"macos","deviceId":"987654321"}
  ```

  之后双方每帧一条 `PeerMessage`，握手与 §6 完全相同。主控端以 `lan-hello.publicKey` 作为 SPAKE2+ 的 idVerifier；从发现列表发起时还要核对它的指纹与 TXT `fp` 一致，不一致说明这个地址上已不是所选设备，中止连接。
- 信任：mDNS 记录与 `lan-hello` 都未经认证，局域网内的攻击者可以伪造或做中间人，但没有密码无法完成 SPAKE2+，冒充信任的设备也通不过验签（§6.4）；identity-proof 与安全码的保证与经服务器时相同。对方声称的设备码未经服务器认证，被控端确认窗口显示主控端的局域网 IP 而不是设备码。
- 被控端限制：只接受私有网段、回环、链路本地来源（与 §5.1 明文 `ws://` 的地址规则相同）；同一 IP 每分钟最多 10 次新连接、同时最多 8 条；连接后 30 秒内没有收到 `connect` 即断开；单帧上限 64 KiB；口令锁定（§7）与经服务器的连接共用。每 15 秒 ping 一次，对方掉线时及时释放连接。
- 主控端：每次连接尝试新开一条 WebSocket（建连与等待 `lan-hello` 各 5 秒超时；建连报错时隔 0.5 秒再试，最多 3 次，超时不重试——Wi-Fi 丢掉几个 ARP 广播就会让在线的设备瞬时“主机不可达”），握手失败或会话结束时关闭。输入设备码且发现列表里有同一设备码的设备时，优先走局域网直连；粘贴的连接信息同时含设备码与局域网地址时先试局域网，连不上再经服务器。
- 会话层把对端地址抽象为 `PeerAddress`：经服务器 relay 时是服务器按已认证身份填写的设备码，局域网直连时是那一条 WebSocket 连接；`PeerHub` 按（地址, sessionId）分发。

## 11. 隐私与数据最小化

| 数据 | 自建信令服务器 | 第三方公共服务器（用户勾选才连） | TURN 中继 | 对方设备 |
|---|---|---|---|---|
| 设备码、身份公钥、平台、版本 | 保存 | 只见密文 | — | 握手时可见 |
| 在线时间 | 仅保存最近一次 | 看得到连接何时建立、断开，是否保存由它决定 | — | — |
| IP 地址 | 访问日志 7 天 | 看得到，是否保存由它决定 | 中继期间 | 非强制中继时可见（ICE 候选） |
| 访问密码 | 永不接触 | 永不接触 | — | 被控端只存验证值 |
| 画面、输入、剪贴板、文件 | 永不接触 | 永不接触 | 只见密文 | — |

## 12. 安全开发要求

1. 所有对外部输入的解析器（`RealtimeCodec`、JSON 消息、SDP、aux 分块）都要有越界测试，并在 CI 中做模糊测试（Kotlin：基于属性的测试；C++：libFuzzer）。
2. 密钥、口令派生值在使用后清零（原生端 `OPENSSL_cleanse`，Kotlin 端 `ByteArray.fill(0)`）；不得写入日志、崩溃报告和分析数据。
3. 比较 MAC、确认值使用常量时间比较。
4. SPAKE2+、HKDF、Sealed 消息在六端用同一组测试向量验证（RFC 9383 附录向量 + 项目自有向量，放在 `core/crypto/src/commonTest/resources`）。
5. V1.0 发布前完成一次第三方安全审计；漏洞报告流程见根目录 `SECURITY.md`。
