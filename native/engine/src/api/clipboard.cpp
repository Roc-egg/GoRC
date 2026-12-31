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

extern "C" GORC_API int gorc_clipboard_set_files(const char *const *paths, size_t count) {
    if (paths == nullptr || count == 0) return GORC_ERR_INVALID_ARGUMENT;
    try {
        std::vector<std::string> files;
        files.reserve(count);
        for (size_t i = 0; i < count; ++i) {
            if (paths[i] == nullptr || paths[i][0] == '\0') return GORC_ERR_INVALID_ARGUMENT;
            files.emplace_back(paths[i]);
        }
        return gorc::clipboard::setFiles(files);
    } catch (...) {
        return GORC_ERR_INTERNAL;
    }
}
