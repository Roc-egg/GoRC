// C API 入口：不让电脑自己睡眠（engine.h 的 gorc_keep_awake_set）。
#include "gorc/engine.h"
#include "power/keep_awake.hpp"

extern "C" GORC_API int gorc_keep_awake_set(int enabled) {
    try {
        return gorc::power::setKeepAwake(enabled != 0);
    } catch (...) {
        return GORC_ERR_INTERNAL;
    }
}
