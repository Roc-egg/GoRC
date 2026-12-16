#include "transport/rtc_logging.hpp"

#include <algorithm>
#include <mutex>
#include <rtc/rtc.hpp>

#include "gorc/engine.h"
#include "util/log.hpp"
#include "util/signals.hpp"

namespace gorc::transport {
namespace {

// 与 gorc_set_log_callback 并发时保证“显式配置”不会被“默认配置”覆盖。
std::mutex configureMutex;
bool configured = false;

void applyLocked(int minLevel, bool hasSink);

log::Level fromRtc(rtc::LogLevel level) {
    switch (level) {
        case rtc::LogLevel::Fatal:
        case rtc::LogLevel::Error:
            return log::Level::Error;
        case rtc::LogLevel::Warning:
            return log::Level::Warn;
        case rtc::LogLevel::Info:
            return log::Level::Info;
        default:
            return log::Level::Debug;
    }
}

// libdatachannel 的 Debug/Verbose 是逐包级别，量大且含地址细节，最多放开到 Info。
rtc::LogLevel toRtc(int minLevel, bool hasSink) {
    if (!hasSink) return rtc::LogLevel::None;
    switch (std::max(minLevel, GORC_LOG_INFO)) {
        case GORC_LOG_INFO:
            return rtc::LogLevel::Info;
        case GORC_LOG_WARN:
            return rtc::LogLevel::Warning;
        default:
            return rtc::LogLevel::Error;
    }
}

}  // namespace

namespace {

void applyLocked(int minLevel, bool hasSink) {
    configured = true;
    rtc::InitLogger(toRtc(minLevel, hasSink), [](rtc::LogLevel level, const std::string &message) {
        log::write(fromRtc(level), "rtc", message);
    });
}

}  // namespace

void configureRtcLogging(int minLevel, bool hasSink) {
    std::lock_guard<std::mutex> lock(configureMutex);
    applyLocked(minLevel, hasSink);
}

void ensureRtcLogging() {
    std::lock_guard<std::mutex> lock(configureMutex);
    if (!configured) applyLocked(GORC_LOG_INFO, false);
}

void prepareTransport() {
    util::ignoreSigpipeIfDefault();
    ensureRtcLogging();
}

}  // namespace gorc::transport
