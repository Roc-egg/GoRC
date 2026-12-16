/*
 * Go远程原生引擎 C API（docs/02-architecture.md §4.2）。
 *
 * 约定：
 * - 只使用 C 类型，所有函数线程安全；返回 int 的函数 0 表示成功，负数为 GORC_ERR_* 错误码。
 * - 句柄由 gorc_*_create 创建、gorc_*_destroy 释放，释放后不得再使用。
 * - 回调在引擎内部线程触发，实现方不得阻塞，也不得在回调里同步销毁触发它的句柄。
 * - 不传递任何视频帧给调用方：采集、编码、传输、解码、渲染都在引擎内完成。
 *
 * 当前只包含版本查询；传输、媒体与加密接口随 B3 批次按文档逐步加入，并递增 GORC_ENGINE_API_VERSION。
 */
#ifndef GORC_ENGINE_H
#define GORC_ENGINE_H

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

/** 返回引擎编译时的 C API 版本，用于与绑定层的 GORC_ENGINE_API_VERSION 比对。 */
GORC_API int gorc_engine_api_version(void);

/** 返回引擎语义版本字符串，例如 "0.1.0"；返回值为静态存储，调用方不得释放。 */
GORC_API const char *gorc_engine_version(void);

#ifdef __cplusplus
}
#endif

#endif /* GORC_ENGINE_H */
