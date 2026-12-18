// 引擎单调时钟（engine.h 的 gorc_clock_now_us，docs/03 §9.2 时钟对齐、docs/04 §11 延迟统计）。
//
// 采集时间戳、abs-capture-time、clock-ping/pong 与接收端的呈现时刻都用这一个时钟，两端的偏差由时钟对齐求出。
// 必须与各平台采集时间戳同源：macOS/iOS 的采集与编码用 CACurrentMediaTime（mach_absolute_time，休眠时不走），
// 这里用同源的 CLOCK_UPTIME_RAW；其他平台用 std::chrono::steady_clock（Windows 为 QPC，与 win::monotonicSeconds 相同）。
#pragma once

#include <chrono>
#include <cstdint>

#if defined(__APPLE__)
#include <time.h>
#endif

namespace gorc::clock {

inline int64_t nowMicros() {
#if defined(__APPLE__)
    return static_cast<int64_t>(clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1000);
#else
    return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch())
        .count();
#endif
}

/** 采集时间戳（同一时钟的秒）→ 微秒。 */
inline int64_t secondsToMicros(double seconds) { return static_cast<int64_t>(seconds * 1e6 + 0.5); }

/**
 * abs-capture-time 的 64 位 NTP 格式（高 32 位秒、低 32 位秒的小数）。我们填的是引擎单调时钟而不是墙上时钟：
 * 只在 GoRC 两端之间使用，偏差由 clock-ping 求出（docs/03 §9.2）。
 */
inline uint64_t microsToNtp(int64_t micros) {
    const uint64_t value = micros < 0 ? 0 : static_cast<uint64_t>(micros);
    const uint64_t seconds = value / 1000000;
    const uint64_t fraction = ((value % 1000000) << 32) / 1000000;
    return (seconds << 32) | fraction;
}

inline int64_t ntpToMicros(uint64_t ntp) {
    const uint64_t seconds = ntp >> 32;
    const uint64_t fraction = ((ntp & 0xFFFFFFFFull) * 1000000 + (1ull << 31)) >> 32;
    return static_cast<int64_t>(seconds * 1000000 + fraction);
}

}  // namespace gorc::clock
