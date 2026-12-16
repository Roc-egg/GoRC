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
 * B2 提供设备身份所需的部分，SPAKE2+、HKDF、AES-GCM、Argon2id 在 B3 加入。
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

#ifdef __cplusplus
}
#endif

#endif /* GORC_ENGINE_H */
