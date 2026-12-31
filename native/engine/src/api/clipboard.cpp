// C API 入口：剪贴板变化计数（engine.h 的 gorc_clipboard_change_count）。
#include "clipboard/clipboard.hpp"

#include "gorc/engine.h"

extern "C" GORC_API int gorc_clipboard_change_count(int64_t *out) {
    if (out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    try {
        return gorc::clipboard::changeCount(*out) ? GORC_OK : GORC_ERR_NOT_SUPPORTED;
    } catch (...) {
        return GORC_ERR_INTERNAL;
    }
}
