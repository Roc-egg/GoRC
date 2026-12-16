// gorc_secret_* 的 C 入口：统一校验参数，再转给 platform/ 下的平台实现。
#include <algorithm>
#include <cstring>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "platform/secret_store.hpp"
#include "util/log.hpp"

namespace {

// 名字在 Windows 上直接用作文件名，只允许不会引起路径问题的字符。
bool validName(const char *name) {
    if (name == nullptr) return false;
    const size_t length = std::strlen(name);
    if (length == 0 || length > GORC_SECRET_MAX_NAME_LENGTH) return false;
    for (size_t i = 0; i < length; ++i) {
        const char c = name[i];
        const bool allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' ||
                             c == '_' || c == '-';
        if (!allowed) return false;
    }
    return name[0] != '.';
}

template <typename Body>
int guarded(Body body) {
    try {
        return body();
    } catch (...) {
        gorc::log::error("secret", "安全存储操作异常");
    }
    return GORC_ERR_INTERNAL;
}

}  // namespace

extern "C" {

GORC_API int gorc_secret_set_directory(const char *directory) {
    if (directory == nullptr || directory[0] == '\0') return GORC_ERR_INVALID_ARGUMENT;
    return guarded([&] { return gorc::platform::secret::setDirectory(directory); });
}

GORC_API int gorc_secret_put(const char *name, const uint8_t *value, size_t length) {
    if (!validName(name) || (value == nullptr && length > 0) || length > GORC_SECRET_MAX_VALUE_LENGTH) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    return guarded([&] { return gorc::platform::secret::put(name, value, length); });
}

GORC_API int gorc_secret_get(const char *name, uint8_t *out, size_t *length) {
    if (!validName(name) || length == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded([&] {
        std::vector<uint8_t> value;
        const int result = gorc::platform::secret::get(name, value);
        if (result != GORC_OK) return result;
        const size_t capacity = *length;
        *length = value.size();
        int status = GORC_OK;
        if (out == nullptr || capacity < value.size()) {
            status = GORC_ERR_BUFFER_TOO_SMALL;
        } else {
            std::copy(value.begin(), value.end(), out);
        }
        // 机密不在引擎内存里多停留。
        std::fill(value.begin(), value.end(), uint8_t{0});
        return status;
    });
}

GORC_API int gorc_secret_delete(const char *name) {
    if (!validName(name)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded([&] { return gorc::platform::secret::remove(name); });
}

}  // extern "C"
