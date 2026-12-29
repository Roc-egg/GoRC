// C API 入口：输入注入（engine.h 的 gorc_input_*）。参数范围在这里校验，C++ 异常不得穿过 C 边界。
// 日志只记操作名：按键、文本属于用户输入内容，不得写进日志（docs/05 §6）。
#include <cstring>
#include <exception>
#include <string>

#include "gorc/engine.h"
#include "input/input_injector.hpp"
#include "util/log.hpp"

namespace {

constexpr const char *kTag = "input";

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

bool inRange(int value, int low, int high) { return value >= low && value <= high; }

}  // namespace

extern "C" {

GORC_API int gorc_input_permission(int request) {
    return guarded("查询输入注入权限", [&] { return gorc::input::permission(request != 0); });
}

GORC_API int gorc_input_pointer(int x, int y, int buttons) {
    using gorc::input::kCoordinateMax;
    if (!inRange(x, 0, kCoordinateMax) || !inRange(y, 0, kCoordinateMax) ||
        (buttons & ~gorc::input::kButtonMask) != 0) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    return guarded("注入指针", [&] { return gorc::input::pointer(x, y, buttons); });
}

GORC_API int gorc_input_wheel(int delta_x, int delta_y) {
    // 与协议的 i16 字段一致。
    if (!inRange(delta_x, -32768, 32767) || !inRange(delta_y, -32768, 32767)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("注入滚轮", [&] { return gorc::input::wheel(delta_x, delta_y); });
}

GORC_API int gorc_input_key(int usage, int pressed, int modifiers) {
    if (!inRange(usage, 0, 0xFFFF) || !inRange(modifiers, 0, 0xFFFF)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("注入按键", [&] { return gorc::input::key(usage, pressed != 0, modifiers); });
}

GORC_API int gorc_input_text(const char *utf8) {
    if (utf8 == nullptr || std::strlen(utf8) > static_cast<size_t>(gorc::input::kMaxTextBytes)) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    return guarded("注入文本", [&] { return gorc::input::text(utf8); });
}

GORC_API int gorc_input_reset(void) {
    return guarded("释放输入", [&] { return gorc::input::reset(); });
}

GORC_API int gorc_input_set_display(int64_t display_id) {
    if (display_id < 0) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("设置输入显示器", [&] { return gorc::input::setDisplay(display_id); });
}

GORC_API int gorc_input_obstacle(void) {
    return guarded("检查输入是否受阻", [&] { return gorc::input::obstacle(); });
}

}  // extern "C"
