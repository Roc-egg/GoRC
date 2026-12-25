// 隐私屏与锁屏的平台接口（engine.h 的 gorc_privacy_screen_*、gorc_session_lock；docs/01 §8.4、ADR-034）。
// 参数由 api/privacy.cpp 校验。macOS、Windows 各有实现，其余平台由 platform/privacy_screen_unsupported.cpp 返回
// GORC_ERR_NOT_SUPPORTED。
#pragma once

#include <cstdint>
#include <vector>

namespace gorc::privacy {

/** 盖住一块显示器的图：BGRA、不透明、无行填充；尺寸可以与显示器不同，按显示器大小拉伸。 */
struct Cover {
    int64_t displayId = 0;
    const uint8_t *bgra = nullptr;
    int width = 0;
    int height = 0;
};

/** 本系统能否把盖住屏幕的窗口排除在采集之外；不能就不提供隐私屏，否则主控端看到的也是它。 */
bool supported();

/** 盖住给出的显示器，其余显示器上的撤掉；已经盖着的只换内容。返回时采集里已经看不到它们。 */
int show(const std::vector<Cover> &covers);
int hide();

/** 能不能锁定当前用户的会话；能锁屏的不一定有隐私屏（Linux，ADR-036）。 */
bool lockSupported();

/** 锁定当前用户的会话（等同于用户自己锁屏）。 */
int lockSession();

}  // namespace gorc::privacy
