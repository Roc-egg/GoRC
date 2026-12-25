// C API 入口：隐私屏与锁屏（engine.h 的 gorc_privacy_screen_*、gorc_session_lock）。参数在这里校验，C++ 异常不得穿过 C 边界。
#include <exception>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "privacy/privacy_screen.hpp"
#include "util/log.hpp"

namespace {

constexpr const char *kTag = "privacy";
/** 一张图的边长上限（8K 显示器），防止错误的尺寸算出越界的长度。 */
constexpr int kMaxSide = 16384;
constexpr size_t kMaxCovers = 16;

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

GORC_API int gorc_privacy_screen_supported(void) {
    return guarded("查询隐私屏", [] { return gorc::privacy::supported() ? 1 : 0; });
}

GORC_API int gorc_privacy_screen_show(const gorc_privacy_cover *covers, size_t count) {
    if (covers == nullptr || count == 0 || count > kMaxCovers) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("显示隐私屏", [&] {
        std::vector<gorc::privacy::Cover> list;
        for (size_t i = 0; i < count; ++i) {
            const gorc_privacy_cover &cover = covers[i];
            if (cover.bgra == nullptr || cover.width <= 0 || cover.height <= 0 || cover.width > kMaxSide ||
                cover.height > kMaxSide) {
                return GORC_ERR_INVALID_ARGUMENT;
            }
            list.push_back({cover.display_id, cover.bgra, cover.width, cover.height});
        }
        if (!gorc::privacy::supported()) return GORC_ERR_NOT_SUPPORTED;
        const int result = gorc::privacy::show(list);
        if (result == GORC_OK) gorc::log::info(kTag, "隐私屏已盖住 " + std::to_string(count) + " 块显示器");
        return result;
    });
}

GORC_API int gorc_privacy_screen_hide(void) {
    return guarded("撤掉隐私屏", [] { return gorc::privacy::hide(); });
}

GORC_API int gorc_session_lock_supported(void) {
    return guarded("查询锁屏能力", [] { return gorc::privacy::lockSupported() ? 1 : 0; });
}

GORC_API int gorc_session_lock(void) {
    return guarded("锁定会话", [] {
        const int result = gorc::privacy::lockSession();
        gorc::log::info(kTag, result == GORC_OK ? "已锁定本机" : "锁定本机失败（" + std::to_string(result) + "）");
        return result;
    });
}

}  // extern "C"
