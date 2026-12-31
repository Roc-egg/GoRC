/*
 * Go远程原生引擎 C API（docs/02-architecture.md §4.2）。
 *
 * 约定：
 * - 只使用 C 类型，所有函数线程安全；返回 int 的函数 0 表示成功，负数为 GORC_ERR_* 错误码。
 * - 句柄由 gorc_*_create 创建、gorc_*_destroy 释放，释放后不得再使用。
 * - 回调在引擎内部线程触发，实现方不得阻塞，也不得在回调里同步销毁触发它的句柄。
 * - 不传递任何视频帧给调用方：采集、编码、传输、解码、渲染都在引擎内完成。
 *
 * 只追加不修改：已发布的函数签名与常量值不得改变；破坏性变更必须递增 GORC_ENGINE_API_VERSION。
 */
#ifndef GORC_ENGINE_H
#define GORC_ENGINE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#  if defined(GORC_ENGINE_BUILDING)
#    define GORC_API __declspec(dllexport)
#  else
#    define GORC_API __declspec(dllimport)
#  endif
#else
#  define GORC_API __attribute__((visibility("default")))
#endif

/** C API 版本；破坏性变更时递增，Kotlin 绑定启动时校验。 */
#define GORC_ENGINE_API_VERSION 1

/** 错误码。 */
#define GORC_OK 0
#define GORC_ERR_INVALID_ARGUMENT (-1)
#define GORC_ERR_NOT_SUPPORTED (-2)
#define GORC_ERR_INTERNAL (-3)
#define GORC_ERR_TIMEOUT (-4)
#define GORC_ERR_NOT_FOUND (-5)
#define GORC_ERR_BUFFER_TOO_SMALL (-6)
/** 系统安全存储暂不可用（如钥匙串被锁、没有默认钥匙串、设备尚未首次解锁）。 */
#define GORC_ERR_UNAVAILABLE (-7)

/* ---------------------------------------------------------------------------------------------
 * 生命周期与版本
 * ------------------------------------------------------------------------------------------- */

/** 返回引擎编译时的 C API 版本，用于与绑定层的 GORC_ENGINE_API_VERSION 比对。 */
GORC_API int gorc_engine_api_version(void);

/** 返回引擎语义版本字符串，例如 "0.1.0"；返回值为静态存储，调用方不得释放。 */
GORC_API const char *gorc_engine_version(void);

/* ---------------------------------------------------------------------------------------------
 * 日志（docs/05 §6）
 * ------------------------------------------------------------------------------------------- */

/** 日志级别，数值与 Kotlin `core:log` 的 `LogLevel` 声明顺序一致。 */
#define GORC_LOG_DEBUG 0
#define GORC_LOG_INFO 1
#define GORC_LOG_WARN 2
#define GORC_LOG_ERROR 3

/**
 * 日志回调。tag 与 message 为 UTF-8，只在回调期间有效。
 * message 在引擎内已把 IP 地址打码（如 192.168.x.x），但调用方仍应按 docs/05 §6 处理后再落盘。
 */
typedef void (*gorc_log_callback)(int level, const char *tag, const char *message, void *user);

/**
 * 设置日志回调；callback 为 NULL 时关闭引擎日志。低于 min_level 的日志不回调。
 * 同时接管 libdatachannel 的日志（tag 为 "rtc"），其最低级别不低于 GORC_LOG_INFO，避免逐包日志。
 */
GORC_API void gorc_set_log_callback(gorc_log_callback callback, void *user, int min_level);

/* ---------------------------------------------------------------------------------------------
 * 诊断
 * ------------------------------------------------------------------------------------------- */

/**
 * 数据通道回环自检（Spike S1，docs/06 B1 闸门）：在进程内创建两个 PeerConnection（只绑定 127.0.0.1，
 * 不访问任何服务器，结果不受本机网络环境影响），完成 ICE、DTLS、SCTP 握手后打开一条数据通道，发送一段随机内容并等待对端原样回显。
 *
 * 阻塞调用，不要在界面线程调用。成功返回 GORC_OK，并在 elapsed_ms 非 NULL 时写入耗时毫秒；
 * 超时返回 GORC_ERR_TIMEOUT；回显内容不一致或 libdatachannel 报错返回 GORC_ERR_INTERNAL。
 */
GORC_API int gorc_diag_datachannel_loopback(int timeout_ms, int *elapsed_ms);

/* ---------------------------------------------------------------------------------------------
 * 密码学原语（ADR-017，docs/03 §3）：Kotlin 只经 CryptoProvider / IdentityKeyStore 调用，不自行实现算法。
 * B2 提供设备身份所需的部分；SPAKE2+ 所需的 HKDF、AES-GCM、Argon2id、P-256 在 B3 加入（见文件末尾）。
 * ------------------------------------------------------------------------------------------- */

#define GORC_SHA256_LENGTH 32
#define GORC_ED25519_SEED_LENGTH 32
#define GORC_ED25519_PUBLIC_KEY_LENGTH 32
#define GORC_ED25519_SIGNATURE_LENGTH 64
/** gorc_random 单次最多生成的字节数。 */
#define GORC_RANDOM_MAX_LENGTH 65536

/** 操作系统 CSPRNG（OpenSSL RAND_bytes）。 */
GORC_API int gorc_random(uint8_t *out, size_t length);

/** SHA-256；out 至少 32 字节。 */
GORC_API int gorc_sha256(const uint8_t *data, size_t length, uint8_t *out);

/**
 * 生成 Ed25519 密钥对：seed_out 为 32 字节私钥种子（RFC 8032 的私钥），public_key_out 为 32 字节公钥。
 * 种子是唯一的机密，调用方负责存入平台安全存储并在用完后清零。
 */
GORC_API int gorc_ed25519_generate(uint8_t *seed_out, uint8_t *public_key_out);

/** 由 32 字节种子计算公钥。 */
GORC_API int gorc_ed25519_public_key(const uint8_t *seed, uint8_t *public_key_out);

/** 用 32 字节种子对消息签名（纯 Ed25519，不预哈希），signature_out 为 64 字节。 */
GORC_API int gorc_ed25519_sign(const uint8_t *seed, const uint8_t *message, size_t length, uint8_t *signature_out);

/** 验证签名：有效返回 1，无效返回 0，参数错误返回负数错误码。 */
GORC_API int gorc_ed25519_verify(const uint8_t *public_key, const uint8_t *message, size_t length,
                                 const uint8_t *signature);

/* ---------------------------------------------------------------------------------------------
 * 平台安全存储（docs/03 §4.1、docs/02 §8）
 * ------------------------------------------------------------------------------------------- */

/**
 * 桌面与鸿蒙的安全存储，按名字保存小段机密字节：
 * - macOS：登录钥匙串的通用密码项，服务名 "com.go.rc.secret"；
 * - Windows：DPAPI（当前用户）加密，密文文件放在 gorc_secret_set_directory 指定目录的 secrets/ 下；
 * - Linux：libsecret（系统钥匙环）；gorc_secret_set_directory 指定的目录用来存共享屏幕的授权凭据（ADR-036）；
 * - 鸿蒙：Asset Store Kit，设备首次解锁后可访问。
 * Android、iOS、Web 由 Kotlin 直接调用平台接口（core:storage），在这些平台上返回 GORC_ERR_NOT_SUPPORTED。
 *
 * 条目名只允许 [A-Za-z0-9._-]，长度 1–128（Windows 上直接用作文件名）；值最长 64 KiB。值不会写进日志。
 */
#define GORC_SECRET_MAX_NAME_LENGTH 128
#define GORC_SECRET_MAX_VALUE_LENGTH 65536

/** 设置保存密文的目录（UTF-8，应用私有数据目录）；只有 Windows 使用，其他平台忽略并返回 GORC_OK。 */
GORC_API int gorc_secret_set_directory(const char *directory);

/** 写入或替换条目。 */
GORC_API int gorc_secret_put(const char *name, const uint8_t *value, size_t length);

/**
 * 读取条目。*length 传入 out 的容量，返回时写入值的实际长度；out 为 NULL 或容量不足时返回
 * GORC_ERR_BUFFER_TOO_SMALL（*length 为所需长度）。条目不存在返回 GORC_ERR_NOT_FOUND。
 */
GORC_API int gorc_secret_get(const char *name, uint8_t *out, size_t *length);

/** 删除条目；不存在时也返回 GORC_OK。 */
GORC_API int gorc_secret_delete(const char *name);

/* ---------------------------------------------------------------------------------------------
 * 端到端加密握手用的原语（B3，docs/03 §3、§6）：HMAC、HKDF、AES-256-GCM、Argon2id 与 SPAKE2+ 需要的 P-256 运算。
 * 全部委托 OpenSSL 3.5；Kotlin 经 core:crypto 的 CryptoProvider 调用，协议流程（SPAKE2+、Sealed）在 Kotlin 里编排。
 * ------------------------------------------------------------------------------------------- */

/** AEAD 认证失败（密文、标签或附加数据被篡改，或密钥不对）。调用方必须中止会话，不得重试或使用输出。 */
#define GORC_ERR_AUTH_FAILED (-8)

#define GORC_HMAC_SHA256_LENGTH 32
/** RFC 5869：HKDF-SHA256 最多输出 255 × 32 字节。 */
#define GORC_HKDF_SHA256_MAX_LENGTH 8160
#define GORC_AES_256_KEY_LENGTH 32
#define GORC_AES_GCM_NONCE_LENGTH 12
#define GORC_AES_GCM_TAG_LENGTH 16
/** 单次 AES-GCM 的明文上限：握手与信令消息都不超过 64 KiB，留足余量，也避免长度相加溢出。 */
#define GORC_AES_GCM_MAX_LENGTH (16 * 1024 * 1024)
/** Argon2id 参数上限：防止对端在 pake-params 里给出离谱参数耗尽本机内存或时间。 */
#define GORC_ARGON2ID_MAX_MEMORY_KIB (1024 * 1024)
#define GORC_ARGON2ID_MAX_ITERATIONS 64
#define GORC_ARGON2ID_MAX_PARALLELISM 16
#define GORC_ARGON2ID_MAX_LENGTH 1024
/** P-256 标量（大端，32 字节）与 SEC1 非压缩点（0x04 ‖ X ‖ Y，65 字节）。 */
#define GORC_P256_SCALAR_LENGTH 32
#define GORC_P256_POINT_LENGTH 65

/** HMAC-SHA256；out 为 32 字节。key 与 data 可以为空（长度 0 时允许 NULL）。 */
GORC_API int gorc_hmac_sha256(const uint8_t *key, size_t key_length, const uint8_t *data, size_t length, uint8_t *out);

/**
 * HKDF-SHA256（RFC 5869，提取 + 扩展）。salt 为空时按 RFC 使用全零盐；info 可以为空。
 * out_length 为 1–GORC_HKDF_SHA256_MAX_LENGTH。
 */
GORC_API int gorc_hkdf_sha256(const uint8_t *ikm, size_t ikm_length, const uint8_t *salt, size_t salt_length,
                              const uint8_t *info, size_t info_length, uint8_t *out, size_t out_length);

/**
 * AES-256-GCM 加密：key 32 字节、nonce 12 字节；out 至少 length + 16 字节，写入“密文 ‖ 16 字节标签”。
 * 同一密钥下 nonce 绝不能重复，由调用方保证（Sealed 消息用严格递增的 seq 构造 nonce）。
 */
GORC_API int gorc_aes_gcm_seal(const uint8_t *key, const uint8_t *nonce, const uint8_t *plaintext, size_t length,
                               const uint8_t *aad, size_t aad_length, uint8_t *out);

/**
 * AES-256-GCM 解密：ciphertext 为“密文 ‖ 16 字节标签”，length ≥ 16；out 至少 length − 16 字节。
 * 认证失败返回 GORC_ERR_AUTH_FAILED，并清零 out，不留下未认证的明文。
 */
GORC_API int gorc_aes_gcm_open(const uint8_t *key, const uint8_t *nonce, const uint8_t *ciphertext, size_t length,
                               const uint8_t *aad, size_t aad_length, uint8_t *out);

/**
 * Argon2id（RFC 9106，版本 0x13），不带 secret 与附加数据。memory_kib ≥ 8 × parallelism；
 * 单线程计算（parallelism 只决定 lane 数，结果与多线程相同）。耗时与内存都较大，不要在界面线程调用。
 */
GORC_API int gorc_argon2id(const uint8_t *password, size_t password_length, const uint8_t *salt, size_t salt_length,
                           uint32_t memory_kib, uint32_t iterations, uint32_t parallelism, uint8_t *out,
                           size_t out_length);

/** 把任意长度的大端整数对 P-256 的阶 n 取模，写入 32 字节大端标量（SPAKE2+ 的 w0 = w0s mod n）。 */
GORC_API int gorc_p256_scalar_reduce(const uint8_t *bytes, size_t length, uint8_t *scalar_out);

/** 生成 [1, n) 内均匀分布的随机标量（OpenSSL CSPRNG）。 */
GORC_API int gorc_p256_scalar_random(uint8_t *scalar_out);

/**
 * 以下点运算的约定：
 * - 标量为 32 字节大端且必须小于 n，否则返回 GORC_ERR_INVALID_ARGUMENT；按常量时间处理（OpenSSL 的阶梯算法）。
 * - 输入点必须是曲线上的非无穷远点（SEC1 非压缩 65 字节），否则返回 GORC_ERR_INVALID_ARGUMENT。
 * - 结果为无穷远点（无法编码）时返回 GORC_ERR_INVALID_ARGUMENT：对 SPAKE2+ 而言这意味着对端构造了恶意份额，必须中止。
 */
GORC_API int gorc_p256_mul_base(const uint8_t *scalar, uint8_t *point_out);

/** point_out = scalar · point。 */
GORC_API int gorc_p256_mul(const uint8_t *scalar, const uint8_t *point, uint8_t *point_out);

/** point_out = a + b。 */
GORC_API int gorc_p256_add(const uint8_t *a, const uint8_t *b, uint8_t *point_out);

/** point_out = a − b。 */
GORC_API int gorc_p256_sub(const uint8_t *a, const uint8_t *b, uint8_t *point_out);

/** 校验 65 字节 SEC1 非压缩点：在曲线上且不是无穷远点返回 1，否则返回 0；参数为 NULL 返回负数错误码。 */
GORC_API int gorc_p256_point_check(const uint8_t *point);

/* ---------------------------------------------------------------------------------------------
 * 对端连接（docs/02 §4.2、docs/03 §6.6、§9.1；ADR-023 P1/P2）
 *
 * 一个 gorc_peer 对应一条 WebRTC 连接（libdatachannel）：创建时按调用方给的规格打开全部预协商数据通道
 * （negotiated = true，两端用同一组 stream id，建链后无需 DCEP 往返）；主控端的 offer 带一条 recvonly 的
 * H.264 视频，被控端的 answer 为 sendonly。每个连接生成一次性 DTLS 证书（ECDSA P-256），不复用。
 *
 * 信令流程：主控端 gorc_peer_create_offer → 经加密通道发给被控端 → 被控端 gorc_peer_create_answer →
 * 主控端 gorc_peer_set_remote_answer；双方的本地候选经 on_local_candidate 逐条发出（Trickle ICE），
 * 收到对端候选调用 gorc_peer_add_remote_candidate。远端描述设置之前收到的候选由引擎暂存，
 * 因此调用方不必关心 offer/answer 与候选到达的先后顺序。
 *
 * 传输与媒体的错误码从 -20 起，与其他分组错开。
 * ------------------------------------------------------------------------------------------- */

/** 连接已关闭，或数据通道尚未打开 / 已关闭。 */
#define GORC_ERR_NOT_CONNECTED (-20)
/** 系统权限未授予（如 macOS“屏幕录制”）；调用方引导用户到系统设置开启。 */
#define GORC_ERR_PERMISSION_DENIED (-21)
/** 调用顺序不对（如被控端调用 create_offer、重复设置远端描述）。 */
#define GORC_ERR_INVALID_STATE (-22)

/** 会话角色，与 Kotlin PeerRole 声明顺序一致。 */
#define GORC_PEER_ROLE_CONTROLLER 0
#define GORC_PEER_ROLE_CONTROLLED 1

/**
 * ICE 候选策略，与 Kotlin IceTransportPolicy 声明顺序一致。RELAY 要在 ice_servers 里给出 TURN：只公布中继候选，也只与
 * 同一台中继服务器上的对方候选通信，不向对方的其他地址发任何包——发了就等于把本机地址告诉对方。
 */
#define GORC_ICE_POLICY_ALL 0
#define GORC_ICE_POLICY_RELAY 1

/** 连接状态，与 Kotlin PeerState 声明顺序一致（语义同 RTCPeerConnectionState）。 */
#define GORC_PEER_STATE_NEW 0
#define GORC_PEER_STATE_CONNECTING 1
#define GORC_PEER_STATE_CONNECTED 2
#define GORC_PEER_STATE_DISCONNECTED 3
#define GORC_PEER_STATE_FAILED 4
#define GORC_PEER_STATE_CLOSED 5

/** 选中候选对的链路类型（docs/02 §5.1），与 Kotlin ConnectionPath 声明顺序一致。 */
#define GORC_PATH_LAN_DIRECT 0
#define GORC_PATH_P2P 1
#define GORC_PATH_RELAY 2

/** 对端连接句柄。 */
typedef struct gorc_peer gorc_peer;

/** 一个 STUN/TURN 服务器；url 形如 stun:host:port、turn:host:port?transport=udp、turns:host:443。 */
typedef struct gorc_ice_server {
    const char *url;
    const char *username;   /* 可为 NULL */
    const char *credential; /* 可为 NULL */
} gorc_ice_server;

/** 一条预协商数据通道（docs/03 §9.1 的 DataChannelSpec）。 */
typedef struct gorc_channel_spec {
    int id;              /* SCTP stream id，0–1023，两端必须一致 */
    const char *label;   /* 只用于诊断 */
    int ordered;         /* 非 0：有序 */
    int max_retransmits; /* < 0：可靠传输；≥ 0：最多重传次数（0 = 不重传） */
} gorc_channel_spec;

typedef struct gorc_peer_config {
    int role;                 /* GORC_PEER_ROLE_* */
    const gorc_ice_server *ice_servers;
    size_t ice_server_count;
    int ice_transport_policy; /* GORC_ICE_POLICY_* */
    const gorc_channel_spec *channels;
    size_t channel_count;     /* 最多 16 条 */
    /** 只在该地址上收集主机候选；NULL 为所有网卡。诊断与测试用 "127.0.0.1"（本机 TUN 代理会让主机候选互不相通）。 */
    const char *bind_address;
} gorc_peer_config;

/**
 * 对端连接回调。全部在引擎线程触发（docs/02 §4.3），只做转发、不得阻塞；
 * 字符串与数据只在回调期间有效。任一回调可为 NULL。gorc_peer_destroy 返回后不再有任何回调。
 */
typedef struct gorc_peer_callbacks {
    /** 本地 ICE 候选（SDP 的 a=candidate 行去掉 "a=" 前缀）与其 mid，经加密通道发给对端。 */
    void (*on_local_candidate)(void *user, const char *candidate, const char *mid);
    /** GORC_PEER_STATE_*。 */
    void (*on_state_changed)(void *user, int state);
    /**
     * 连接建立时报告链路类型 GORC_PATH_*。对端候选晚于连通性检查到达时先报 P2P（prflx），候选到达后改报真实类型，
     * 这一次回调发生在调用 gorc_peer_add_remote_candidate 的线程上。
     */
    void (*on_path_changed)(void *user, int path);
    void (*on_channel_open)(void *user, int channel_id);
    void (*on_channel_closed)(void *user, int channel_id);
    /** binary 非 0 为二进制消息，否则为 UTF-8 文本（不含结尾 0）。 */
    void (*on_channel_message)(void *user, int channel_id, const uint8_t *data, size_t length, int binary);
} gorc_peer_callbacks;

/** 创建对端连接；callbacks 与 config 中的内容在调用期间复制，user 原样传给回调。 */
GORC_API int gorc_peer_create(const gorc_peer_config *config, const gorc_peer_callbacks *callbacks, void *user,
                              gorc_peer **out);

/** 主控端：生成 offer 并设为本地描述，开始收集候选。*sdp_out 由 gorc_free 释放。 */
GORC_API int gorc_peer_create_offer(gorc_peer *peer, char **sdp_out);

/** 被控端：设置远端 offer，生成 answer 并设为本地描述。*sdp_out 由 gorc_free 释放。 */
GORC_API int gorc_peer_create_answer(gorc_peer *peer, const char *offer_sdp, char **sdp_out);

/** 主控端：设置被控端的 answer。 */
GORC_API int gorc_peer_set_remote_answer(gorc_peer *peer, const char *answer_sdp);

/** 添加对端候选；candidate 为空串表示对端收集结束（忽略）。远端描述设置前到达的候选先暂存。 */
GORC_API int gorc_peer_add_remote_candidate(gorc_peer *peer, const char *candidate, const char *mid);

/**
 * DTLS 握手中对端实际出示的证书指纹，格式与 SDP 的 a=fingerprint 值相同（"sha-256 AB:CD:…"）。
 * 握手完成前返回 GORC_ERR_NOT_FOUND。调用方必须与已认证 SDP 中的指纹比对（docs/03 §6.6）。*out 由 gorc_free 释放。
 */
GORC_API int gorc_peer_remote_fingerprint(gorc_peer *peer, char **out);

/** 关闭连接并释放句柄；返回后不再有回调（在其他线程上正在执行的回调会先等它结束）。 */
GORC_API void gorc_peer_destroy(gorc_peer *peer);

/** 释放引擎分配并交给调用方的内存（SDP、指纹）；NULL 忽略。 */
GORC_API void gorc_free(void *pointer);

/** 发送一条消息；通道未打开返回 GORC_ERR_NOT_CONNECTED，id 不存在返回 GORC_ERR_NOT_FOUND。 */
GORC_API int gorc_channel_send(gorc_peer *peer, int channel_id, const uint8_t *data, size_t length, int binary);

/** 发送缓冲中尚未发出的字节数；指针通道超过阈值时调用方应丢弃旧位置。 */
GORC_API int gorc_channel_buffered_amount(gorc_peer *peer, int channel_id, size_t *out);

/* ---------------------------------------------------------------------------------------------
 * 视频（docs/04）：采集、编码、RTP 打包与接收端组帧、解码、渲染都在引擎内完成，帧不交给调用方（ADR-003）。
 * 当前只有 macOS 实现（ScreenCaptureKit + VideoToolbox，ADR-023 P2），其他平台返回 GORC_ERR_NOT_SUPPORTED。
 * ------------------------------------------------------------------------------------------- */

/** 视频源：主显示器，或合成测试画面（不需要屏幕录制权限，用于自检与测试）。 */
#define GORC_VIDEO_SOURCE_SCREEN 0
#define GORC_VIDEO_SOURCE_TEST_PATTERN 1
/** 四分之一是噪点的合成画面：几乎不可压缩，编码器会用满目标码率，用于测试带宽自适应（只有 macOS 实现）。 */
#define GORC_VIDEO_SOURCE_TEST_NOISE 2

typedef struct gorc_video_sender_config {
    int source;        /* GORC_VIDEO_SOURCE_* */
    int max_long_side; /* 长边上限（像素），≤ 0 取 1920 */
    int fps;           /* ≤ 0 取 60 */
    int bitrate_kbps;  /* ≤ 0 取 12000 */
    int show_cursor;   /* 非 0：光标画进画面；主控端本地绘制光标后用 gorc_video_sender_show_cursor 关掉 */
} gorc_video_sender_config;

/**
 * 被控端：开始采集并推流。可以在连接建立前调用，视频轨打开后才真正发送，并在打开时与收到 PLI 时出关键帧。
 * 已在推流时返回 GORC_ERR_INVALID_STATE；屏幕录制未授权返回 GORC_ERR_PERMISSION_DENIED。
 * 首次调用会等待系统枚举显示器（通常数十毫秒），不要在界面线程调用。
 */
GORC_API int gorc_video_sender_start(gorc_peer *peer, const gorc_video_sender_config *config);

/** 停止推流；未推流时也返回 GORC_OK。 */
GORC_API int gorc_video_sender_stop(gorc_peer *peer);

/** 请求下一帧为关键帧（IDR，前面带 SPS/PPS）。 */
GORC_API int gorc_video_sender_request_keyframe(gorc_peer *peer);

/**
 * 主控端：开始接收、解码并渲染；已在接收时只更换渲染目标。
 * render_target 为平台图层：macOS 为 CALayer *（引擎在其中添加一个铺满的子图层，并自行持有引用）；
 * Windows 为 HWND（引擎在其上建交换链；更换或传 NULL 时同步释放，调用方随后可以销毁窗口）；
 * Linux 为 X11 窗口编号（返回后引擎不再使用旧窗口，调用方随后可以销毁它）；
 * NULL 表示只解码不显示（诊断与测试）。macOS 的图层操作在主线程异步完成，可以从任意线程调用。
 */
GORC_API int gorc_video_receiver_start(gorc_peer *peer, void *render_target);

/** 停止接收并从渲染目标上移除子图层；未接收时也返回 GORC_OK。 */
GORC_API int gorc_video_receiver_stop(gorc_peer *peer);

/** 视频统计（自会话开始累计）；发送端只填 frames_sent/keyframes_sent，接收端只填其余字段。 */
typedef struct gorc_video_stats {
    uint64_t frames_sent;
    uint64_t keyframes_sent;
    uint64_t frames_received; /* 组好的帧 */
    uint64_t frames_decoded;
    uint64_t frames_dropped; /* 等待关键帧期间丢弃或解码失败 */
    int width;               /* 最近一次解码输出的尺寸 */
    int height;
} gorc_video_stats;

GORC_API int gorc_video_get_stats(gorc_peer *peer, gorc_video_stats *out);

/**
 * 屏幕采集权限：返回 1 已授权、0 未授权；不支持的平台返回 GORC_ERR_NOT_SUPPORTED。
 * Linux 的 X11 会话不需要授权；Wayland 会话与 Android 相同，但允许过的可以记住。
 * Android 每次会话都要用户在系统弹窗里允许共享屏幕：1 表示正在共享，请求后由用户答复，调用方稍后再查。
 * request 非 0 且未授权时会弹出系统授权提示（macOS“屏幕录制”，用户授权后通常要重启应用才生效）。
 */
GORC_API int gorc_screen_capture_permission(int request);

/**
 * 结束本次会话的屏幕共享，系统的共享提示随之消失（鸿蒙、Linux 的 Wayland 会话：授权由引擎持有，断线重连时不能停，
 * 只有会话真正结束才调用）。
 * 不需要这一步的平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_screen_capture_stop(void);

/**
 * iOS 的屏幕画面由宿主送入（ADR-032）：iOS 27 起是主应用里的 ScreenCaptureKit，更早的版本是 ReplayKit 广播扩展。
 * 宿主用它告诉引擎现在处于哪一步，gorc_screen_capture_permission 据此返回。
 */
#define GORC_SCREEN_FEED_NONE 0    /* 这个进程不能共享屏幕（缺省）：权限查询返回 GORC_ERR_NOT_SUPPORTED */
#define GORC_SCREEN_FEED_IDLE 1    /* 能共享，还没有得到用户允许：返回 0 */
#define GORC_SCREEN_FEED_ACTIVE 2  /* 正在送入画面：返回 1 */

/** 设置上面的状态；离开 ACTIVE 时丢弃留着的画面。其他平台返回 GORC_ERR_NOT_SUPPORTED。 */
GORC_API int gorc_screen_feed_set_state(int state);

/**
 * 送入一帧屏幕：pixel_buffer 为 CVPixelBufferRef，orientation 为系统标注的 CGImagePropertyOrientation（1 为正立）。
 * 在系统的采集回调线程上调用，不阻塞；引擎需要时自行持有引用。
 */
GORC_API int gorc_screen_frame_submit(void *pixel_buffer, int orientation);

/* ==================================================================================================
 * 输入注入（被控端，ADR-023 P3；docs/02 §4.2、docs/03 §9.3）
 *
 * 把主控端经 gorc-input / gorc-pointer 发来的事件注入本机，效果与本机键鼠相同。会话授权（control 权限）
 * 由调用方检查，引擎只负责注入。坐标是主显示器（即 gorc_video_sender_start 采集的显示器）上的归一化值
 * 0–65535；按钮与修饰键位图与 RealtimeCodec 相同。可以从任意线程调用，引擎内部串行化。
 * macOS 用 CGEvent，需要“辅助功能”授权（未授权时系统静默丢弃事件）；Windows 用 SendInput，不需要授权
 * （权限更高的窗口与 UAC 安全桌面收不到）；Linux 的 X11 会话用 XTest，不需要授权，Wayland 会话经系统门户，
 * 与屏幕采集在同一个弹窗里授权（ADR-036）；其他平台暂返回 GORC_ERR_NOT_SUPPORTED。
 * ================================================================================================== */

/** 输入注入权限：1 已授权、0 未授权；request 非 0 且未授权时弹出系统授权提示（macOS“辅助功能”）。 */
GORC_API int gorc_input_permission(int request);

/**
 * 指针移到 (x, y)，并把按钮状态设为 buttons（bit0 左、bit1 右、bit2 中、bit3 后退、bit4 前进）：
 * 与上一次相比新按下的按钮发按下事件、松开的发抬起事件，按住按钮时的移动按拖动注入。
 */
GORC_API int gorc_input_pointer(int x, int y, int buttons);

/** 滚轮，单位 1/120 格：delta_y > 0 向上（远离用户）滚，delta_x > 0 向右滚。 */
GORC_API int gorc_input_wheel(int delta_x, int delta_y);

/**
 * 按键：usage 为 USB HID 键盘页（0x07）用法码，按物理键位注入、由本机键盘布局解释；pressed 非 0 为按下，
 * 已按下的键再次按下视为自动重复。modifiers 为这次按键之后的修饰键位图。不认识的 usage 返回 GORC_ERR_NOT_FOUND。
 */
GORC_API int gorc_input_key(int usage, int pressed, int modifiers);

/** 直接输入一段 UTF-8 文本（主控端输入法上屏的文字，≤ 1024 字节），不经本机键盘布局。 */
GORC_API int gorc_input_text(const char *utf8);

/** 抬起仍按着的全部按钮与按键：会话结束时调用，避免对方断开后本机按键“卡住”。 */
GORC_API int gorc_input_reset(void);

/* ==================================================================================================
 * 推流参数调整（画质档位，docs/04 §3）
 *
 * 被控端按主控端选的档位、链路类型与带宽估计算出编码目标（core:media 的 QualityPolicy），推流中经这里下发。
 * 编码尺寸由长边上限按显示器宽高比算出，偶数，且不超过 H.264 level 5.2（4096×2304，36864 个宏块）。
 * ================================================================================================== */

/**
 * 被控端：推流中更改长边上限、帧率与码率；≤ 0 的参数保持当前值。不阻塞，在采集线程的下一次处理时生效：
 * 只改码率时直接作用于编码器；尺寸或帧率变化时调整采集并重建编码器，新编码器的第一帧是带 SPS/PPS 的关键帧。
 * 未推流返回 GORC_ERR_INVALID_STATE。
 */
GORC_API int gorc_video_sender_set_target(gorc_peer *peer, int max_long_side, int fps, int bitrate_kbps);

/** 被控端推流状态：采集显示器的原始参数与当前编码参数。 */
typedef struct gorc_video_sender_state {
    int source_width; /* 采集显示器的像素尺寸（合成测试画面为 1920×1080） */
    int source_height;
    int refresh_rate; /* 采集显示器刷新率（Hz）；系统不报告时为 60 */
    int width;        /* 当前编码尺寸；更改尺寸后在新尺寸的第一帧编码时更新 */
    int height;
    int fps;          /* 目标帧率 */
    int bitrate_kbps; /* 目标码率 */
} gorc_video_sender_state;

/** 读取推流状态；未推流返回 GORC_ERR_INVALID_STATE。 */
GORC_API int gorc_video_sender_get_state(gorc_peer *peer, gorc_video_sender_state *out);

/* ==================================================================================================
 * 多显示器（docs/04 §7；控制消息 displays / select-display，docs/03 §9.2）
 *
 * 显示器 id 在显示器保持连接期间不变：macOS 为 CGDirectDisplayID，Windows 为 \\.\DISPLAYn 的 n，Linux 由接口名算出（Wayland 为用户允许的第几块）。
 * 0 表示“主显示器”。采集与输入注入各自记着当前显示器，调用方切换时两者都要设置。
 * ================================================================================================== */

/** 显示器名称的缓冲大小（含结尾 0）；名称过长时截断到完整的 UTF-8 字符。 */
#define GORC_DISPLAY_NAME_LENGTH 64

typedef struct gorc_display_info {
    int64_t id;
    int x;             /* 在桌面上的位置（macOS 为点，Windows 为像素），只用于排列顺序 */
    int y;
    int width;         /* 像素尺寸 */
    int height;
    int refresh_rate;  /* Hz；系统不报告时为 60 */
    int scale_percent; /* 系统缩放：Retina 为 200，Windows 为 DPI / 96 × 100 */
    int primary;       /* 非 0：主显示器 */
    char name[GORC_DISPLAY_NAME_LENGTH]; /* UTF-8；取不到时为空串 */
} gorc_display_info;

/**
 * 枚举可以采集的显示器（没有关闭、没有镜像到别的显示器）。最多写入 capacity 个，*count 为实际数量（可能大于 capacity）。
 * 不支持的平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_display_list(gorc_display_info *out, size_t capacity, size_t *count);

/**
 * 被控端：推流中改为采集 display_id（0 为主显示器）。不阻塞：采集在自己的线程上切换，之后的第一帧为关键帧，
 * 尺寸不同时重建编码器；推流状态的显示器尺寸与刷新率随之更新。
 * 未推流返回 GORC_ERR_INVALID_STATE，显示器不存在返回 GORC_ERR_NOT_FOUND。
 */
GORC_API int gorc_video_sender_select_display(gorc_peer *peer, int64_t display_id);

/**
 * 之后的 gorc_input_pointer 坐标映射到 display_id（0 为主显示器）。显示器之后被拔掉时退回主显示器。
 * 显示器不存在返回 GORC_ERR_NOT_FOUND（映射不变）；不支持的平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_input_set_display(int64_t display_id);

/* 注入的键鼠眼下为什么不起作用（gorc_input_obstacle）。 */
#define GORC_INPUT_OBSTACLE_NONE 0
#define GORC_INPUT_OBSTACLE_ELEVATED_WINDOW 1 /* 前台窗口的权限比本进程高（以管理员身份运行） */
#define GORC_INPUT_OBSTACLE_SECURE_DESKTOP 2  /* 锁屏、UAC 确认等系统的安全桌面 */
#define GORC_INPUT_OBSTACLE_UNRESPONSIVE 3    /* 注入了移动，光标却没有动，原因不明（例如被安全软件拦下） */

/**
 * 注入的键鼠眼下起不起作用，返回 GORC_INPUT_OBSTACLE_*。Windows 拦下注入时不报错，gorc_input_pointer 等照样返回成功，
 * 所以要单独查；会话期间约每秒查一次。只有 Windows 会返回 NONE 以外的值；不能注入的平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_input_obstacle(void);

/* ==================================================================================================
 * 光标分离（被控端，docs/04 §7；gorc-cursor 与 gorc-aux 光标形状，docs/03 §9.3、§9.4）
 *
 * 主控端在本地绘制被控端的光标：被控端按显示器刷新率读取光标位置与形状编号经 gorc-cursor 发送，
 * 形状变化时把形状对象经 gorc-aux 发一次，主控端按编号缓存。主控端声明会自己画光标后，
 * 被控端用 gorc_video_sender_show_cursor 让采集不再把光标画进画面。
 * ================================================================================================== */

/** 光标形状的最大宽高（像素）。 */
#define GORC_CURSOR_MAX_SIZE 256
/** 形状对象：u16 width, u16 height, u16 hot_x, u16 hot_y（小端）+ RGBA8 预乘像素，按行从上到下。 */
#define GORC_CURSOR_SHAPE_HEADER_LENGTH 8
#define GORC_CURSOR_SHAPE_MAX_LENGTH (GORC_CURSOR_SHAPE_HEADER_LENGTH + GORC_CURSOR_MAX_SIZE * GORC_CURSOR_MAX_SIZE * 4)

typedef struct gorc_cursor_state {
    int visible;       /* 非 0：光标显示着，且在 display_id 这块显示器上 */
    int x;             /* 相对该显示器的归一化坐标 0–65535（与 gorc_input_pointer 互逆）；不在其上时取最近的边缘 */
    int y;
    uint32_t shape_id; /* 当前形状对象 SHA-256 的前 4 字节（小端）；0 表示还没有取到形状 */
} gorc_cursor_state;

/**
 * 读取光标位置与当前形状编号，可以从任意线程以显示器刷新率调用（只读系统状态，几微秒）。
 * 形状在后台按需更新（macOS 在主线程上读系统光标），编号变化后用 gorc_cursor_copy_shape 取形状对象。
 * 显示器不存在返回 GORC_ERR_NOT_FOUND；不支持的平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_cursor_get_state(int64_t display_id, gorc_cursor_state *out);

/**
 * 复制编号为 shape_id 的形状对象（引擎保留最近的几个形状）。*length 为对象长度；capacity 不够时返回
 * GORC_ERR_BUFFER_TOO_SMALL（*length 仍给出所需长度），已不在缓存里返回 GORC_ERR_NOT_FOUND。
 */
GORC_API int gorc_cursor_copy_shape(uint32_t shape_id, uint8_t *out, size_t capacity, size_t *length);

/**
 * 被控端：推流中切换是否把光标画进画面（gorc_video_sender_config.show_cursor 的运行时版本）。不阻塞，
 * 采集线程下一次处理时生效并重编当前画面。未推流返回 GORC_ERR_INVALID_STATE。
 */
GORC_API int gorc_video_sender_show_cursor(gorc_peer *peer, int show);

/* ==================================================================================================
 * 延迟统计（docs/04 §11、§12.1 自动法；时钟对齐 docs/03 §9.2）
 *
 * 被控端每帧在 abs-capture-time 扩展里写入引擎单调时钟的采集时刻；主控端在帧解码并交给显示时记下
 * “呈现时刻 − 采集时刻”。两端时钟不同源：这个差值加上时钟偏差 θ（被控端时钟 − 主控端时钟，由会话层用 clock-ping
 * 以 gorc_clock_now_us 求出）才是端到端延迟。
 * ================================================================================================== */

/** 引擎单调时钟（微秒）：与采集时间戳同源，clock-ping/pong 的时间戳都用它。 */
GORC_API int64_t gorc_clock_now_us(void);

typedef struct gorc_video_latency {
    int samples;    /* 最近 2 秒内带采集时刻、已呈现的帧数；0 表示没有数据（对端是不写扩展的旧版本或还没有画面） */
    int64_t p50_us; /* “呈现 − 采集”的中位数（未加时钟偏差） */
    int64_t p95_us;
} gorc_video_latency;

/** 主控端：最近 2 秒的“呈现 − 采集”分位数。 */
GORC_API int gorc_video_get_latency(gorc_peer *peer, gorc_video_latency *out);

/** 编码或解码由谁完成。 */
#define GORC_CODEC_UNKNOWN 0 /* 还没有建好，或系统不说明 */
#define GORC_CODEC_HARDWARE 1
#define GORC_CODEC_SOFTWARE 2

/** 编解码器名称的缓冲大小（含结尾 0）；过长时截断到完整的 UTF-8 字符。 */
#define GORC_CODEC_NAME_LENGTH 96

/** 统计面板用的编解码细节：encoder_ 开头的只有被控端推流时有，其余只有主控端接收时有。 */
typedef struct gorc_video_details {
    int encoder_kind; /* GORC_CODEC_* */
    char encoder_name[GORC_CODEC_NAME_LENGTH];
    int encoder_us; /* 最近 2 秒每帧“采集 → 编码完成”的中位数（微秒）；没有样本为 0 */
    int decoder_kind;
    char decoder_name[GORC_CODEC_NAME_LENGTH];
    uint64_t bytes_received; /* 收到的视频码流，不含包头与重传；与 frames_received 同时开始累计 */
} gorc_video_details;

GORC_API int gorc_video_get_details(gorc_peer *peer, gorc_video_details *out);

/* ==================================================================================================
 * 网络状况（被控端，docs/04 §4）
 *
 * 主控端逐包回报到达时刻（传输层反馈），引擎据此估计可用带宽，并按它匀速发送。估计下降时引擎立即压低编码码率，
 * 尺寸与帧率由调用方按 gorc_peer_get_network 的结果决定（core:media 的画质控制器，约每 200 ms 一次）。
 * ================================================================================================== */

typedef struct gorc_network_state {
    int available_kbps; /* 估计的可用带宽（含重传与包头），编码码率应留出约一成余量 */
    int rtt_ms;         /* 近几秒的最小往返；反馈有最多 50 ms 的攒批延迟，略偏大 */
    int loss_permille;  /* 丢包率（千分比，重传之前） */
} gorc_network_state;

/** 被控端：读取网络状况。对端还没有回反馈（刚连上，或不支持的旧版本）返回 GORC_ERR_NOT_FOUND，此时按链路类型假定。 */
GORC_API int gorc_peer_get_network(gorc_peer *peer, gorc_network_state *out);

/* ==================================================================================================
 * 隐私屏与锁屏（被控端桌面，ADR-034）
 *
 * 隐私屏盖住本机的屏幕，采集时把它排除在外：旁边的人看不到桌面，主控端看到的画面不变；鼠标事件穿过它，
 * 注入的操作照常落到下面的窗口。本进程的置顶窗口（“正在被控制 · 断开”浮条）始终在它之上。
 * 不要在界面线程上调用：要等系统更新采集的内容，通常几十毫秒，最多数秒。
 * ================================================================================================== */

/** 盖住一块显示器的图：bgra 为 width × height × 4 字节，不透明、无行填充；按显示器大小拉伸。调用返回后即可释放。 */
typedef struct gorc_privacy_cover {
    int64_t display_id; /* gorc_display_info.id */
    const uint8_t *bgra;
    int width;
    int height;
} gorc_privacy_cover;

/** 本系统能不能提供隐私屏：1 能、0 不能（手机、鸿蒙，以及早于 Windows 10 2004 的 Windows）。 */
GORC_API int gorc_privacy_screen_supported(void);

/**
 * 盖住给出的显示器，不在其中的撤掉；已经盖着的只换内容。返回 GORC_OK 时主控端的画面里已经没有它。
 * 不能把它排除在采集之外时什么也不显示并返回错误码。
 */
GORC_API int gorc_privacy_screen_show(const gorc_privacy_cover *covers, size_t count);

/** 撤掉隐私屏；没有显示时也返回 GORC_OK。 */
GORC_API int gorc_privacy_screen_hide(void);

/** 本系统能不能由应用锁屏：1 能、0 不能。 */
GORC_API int gorc_session_lock_supported(void);

/** 锁定当前用户的会话，等同于用户自己锁屏。 */
GORC_API int gorc_session_lock(void);

/* ==================================================================================================
 * 自动解锁（被控端 macOS，ADR-035）
 *
 * 远程连上时本机锁着，由应用输入登录密码解锁。密码由调用方存在系统安全存储里，引擎不保存、不写日志。
 * 都会阻塞（最多约 10 秒），不要在界面线程上调用。
 * ================================================================================================== */

/** 本系统能不能由应用解锁：1 能、0 不能。Windows 的锁屏在受保护的桌面上，普通应用做不到。 */
GORC_API int gorc_session_unlock_supported(void);

/** 1 锁着、0 没有锁，< 0 为错误码。 */
GORC_API int gorc_session_is_locked(void);

/** 点亮屏幕并等显示器可用；已经亮着时立即返回。 */
GORC_API int gorc_session_wake(void);

/** 当前用户的登录密码对不对：GORC_OK 或 GORC_ERR_AUTH_FAILED。 */
GORC_API int gorc_session_check_password(const char *password_utf8);

/**
 * 锁着时输入密码解锁，成功后返回 GORC_OK；没有锁时什么也不做并返回 GORC_OK。密码不对返回 GORC_ERR_AUTH_FAILED，
 * 不重试。没有“辅助功能”权限返回 GORC_ERR_PERMISSION_DENIED。
 */
GORC_API int gorc_session_unlock(const char *password_utf8);

/* ==================================================================================================
 * 被控端的声音（ADR-045，docs/04 §10）
 *
 * Opus 48 kHz 立体声，走与画面同一条连接里单独的音频轨。两端都要在交换 SDP 之前调用 gorc_audio_enable；
 * 主控端的 offer 里才有这条轨，被控端没有调用时拒绝它。
 * ================================================================================================== */

/** 给这条连接加上（主控端）或接受（被控端）音频轨。只能在 create_offer / create_answer 之前调用。 */
GORC_API int gorc_audio_enable(gorc_peer *peer);

/** 声音从哪里来 */
#define GORC_AUDIO_SOURCE_SYSTEM 0 /* 系统正在播放的声音 */
#define GORC_AUDIO_SOURCE_TONE 1   /* 440 Hz，不需要权限，供自检与测试 */

/** 本系统能不能采集播放的声音：1 能、0 不能（iOS、鸿蒙、早于 13 的 macOS、早于 10 的 Android）。不申请权限。 */
GORC_API int gorc_audio_capture_supported(void);

/**
 * 被控端：开始采集并发送；已经在发送时返回 GORC_OK。没有系统权限返回 GORC_ERR_PERMISSION_DENIED，
 * 对方没有要这条轨返回 GORC_ERR_NOT_FOUND。可能阻塞几百毫秒，不要在界面线程上调用。
 */
GORC_API int gorc_audio_sender_start(gorc_peer *peer, int source);

/** 停止采集与发送；没有在发送时也返回 GORC_OK。 */
GORC_API int gorc_audio_sender_stop(gorc_peer *peer);

/** 声音放到哪里 */
#define GORC_AUDIO_OUTPUT_DEVICE 0  /* 系统的默认输出设备 */
#define GORC_AUDIO_OUTPUT_DISCARD 1 /* 照常解码，不出声，供测试 */

/** 主控端：开始播放收到的声音；已经在播放时返回 GORC_OK。没有输出设备返回 GORC_ERR_UNAVAILABLE。 */
GORC_API int gorc_audio_receiver_start(gorc_peer *peer, int output);

/** 停止播放；没有在播放时也返回 GORC_OK。 */
GORC_API int gorc_audio_receiver_stop(gorc_peer *peer);

typedef struct gorc_audio_stats {
    uint64_t packets_sent;
    uint64_t packets_received;
    uint64_t packets_lost;     /* 一直没等到的 */
    uint64_t frames_concealed; /* 补出来的，每帧 10 ms */
    int buffer_ms;             /* 现在攒着多少 */
    int peak_permille;         /* 上次读取之后放出来的最大音量，0–1000 */
} gorc_audio_stats;

GORC_API int gorc_audio_get_stats(gorc_peer *peer, gorc_audio_stats *out);

/* ==================================================================================================
 * 剪贴板（桌面，ADR-043）
 * ================================================================================================== */

/**
 * 系统剪贴板变过多少次，写入 *out；只用来与上一次比较是否相同，不读取内容。可从任意线程调用，开销很小。
 * 手机上（由上层直接用系统接口）与没有图形会话时返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_clipboard_change_count(int64_t *out);

/**
 * 把 count 个文件或文件夹（UTF-8 的完整路径）放进剪贴板，替换原来的内容；系统的文件管理器可以直接粘贴（ADR-044）。
 * 只有 macOS 需要由引擎来写，其他平台返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_clipboard_set_files(const char *const *paths, size_t count);

/* ==================================================================================================
 * 不让电脑自己睡眠（桌面，ADR-046）
 * ================================================================================================== */

/**
 * enabled 非 0 时，接着电源的电脑空闲多久都不自己睡眠，屏幕照常熄灭；用电池时不拦。不跟踪电源的变化：调用方每隔一阵
 * 再调用一次，没有变化时什么也不做。进程退出后自动放开。手机与没有相应服务的 Linux 桌面返回 GORC_ERR_NOT_SUPPORTED。
 */
GORC_API int gorc_keep_awake_set(int enabled);

#ifdef __cplusplus
}
#endif

#endif /* GORC_ENGINE_H */
