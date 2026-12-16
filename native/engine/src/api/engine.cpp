// C API 入口：参数校验、异常拦截，再转给各子模块。C++ 异常不得穿过 C 边界（调用方是 JNI / Kotlin/Native）。
#include <exception>
#include <string>

#include "gorc/engine.h"
#include "transport/loopback.hpp"
#include "transport/rtc_logging.hpp"
#include "util/log.hpp"

#ifndef GORC_ENGINE_VERSION_STRING
#error "GORC_ENGINE_VERSION_STRING 由 CMake 注入"
#endif

namespace {

constexpr const char *kTag = "engine";

template <typename Body>
int guarded(const char *operation, Body body) {
    try {
        return body();
    } catch (const std::exception &error) {
        gorc::log::error(kTag, std::string(operation) + " 异常：" + error.what());
    } catch (...) {
        gorc::log::error(kTag, std::string(operation) + " 未知异常");
    }
    return GORC_ERR_INTERNAL;
}

}  // namespace

extern "C" {

GORC_API int gorc_engine_api_version(void) { return GORC_ENGINE_API_VERSION; }

GORC_API const char *gorc_engine_version(void) { return GORC_ENGINE_VERSION_STRING; }

GORC_API void gorc_set_log_callback(gorc_log_callback callback, void *user, int min_level) {
    if (min_level < GORC_LOG_DEBUG) min_level = GORC_LOG_DEBUG;
    if (min_level > GORC_LOG_ERROR) min_level = GORC_LOG_ERROR;
    gorc::log::setSink(callback, user, min_level);
    gorc::transport::configureRtcLogging(min_level, callback != nullptr);
}

GORC_API int gorc_diag_datachannel_loopback(int timeout_ms, int *elapsed_ms) {
    if (timeout_ms <= 0) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("数据通道回环", [&] { return gorc::transport::datachannelLoopback(timeout_ms, elapsed_ms); });
}

}  // extern "C"
