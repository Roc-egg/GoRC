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

#ifdef __cplusplus
}
#endif

#endif /* GORC_ENGINE_H */
