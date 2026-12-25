// C API 入口：自动解锁（engine.h 的 gorc_session_*）。密码不写日志，用完即清零。
#include <cstring>
#include <exception>
#include <string>

#include "gorc/engine.h"
#include "session/session_unlock.hpp"
#include "util/log.hpp"

namespace {

constexpr const char *kTag = "session";
constexpr size_t kMaxPasswordBytes = 1024;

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

/** 析构时清零的密码副本。 */
class Password {
public:
    explicit Password(const char *utf8) : text_(utf8) {}
    ~Password() {
        volatile char *bytes = text_.data();
        for (size_t i = 0; i < text_.size(); ++i) bytes[i] = 0;
    }
    Password(const Password &) = delete;
    Password &operator=(const Password &) = delete;
    const std::string &text() const { return text_; }

private:
    std::string text_;
};

bool valid(const char *password) {
    return password != nullptr && password[0] != '\0' && std::strlen(password) <= kMaxPasswordBytes;
}

}  // namespace

extern "C" {

GORC_API int gorc_session_unlock_supported(void) {
    return guarded("查询自动解锁", [] { return gorc::session::unlockSupported() ? 1 : 0; });
}

GORC_API int gorc_session_is_locked(void) {
    return guarded("查询锁屏", [] { return gorc::session::isLocked(); });
}

GORC_API int gorc_session_wake(void) {
    return guarded("点亮屏幕", [] { return gorc::session::wake(); });
}

GORC_API int gorc_session_check_password(const char *password_utf8) {
    if (!valid(password_utf8)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("验证登录密码", [&] {
        const Password password(password_utf8);
        return gorc::session::checkPassword(password.text());
    });
}

GORC_API int gorc_session_unlock(const char *password_utf8) {
    if (!valid(password_utf8)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("自动解锁", [&] {
        const Password password(password_utf8);
        const int result = gorc::session::unlock(password.text());
        gorc::log::info(kTag, result == GORC_OK ? "本机已解锁" : "自动解锁失败（" + std::to_string(result) + "）");
        return result;
    });
}

}  // extern "C"
