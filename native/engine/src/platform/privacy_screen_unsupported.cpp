// 没有隐私屏的平台：手机与鸿蒙的系统会把盖在上面的图层一起录进画面，做不到只挡住本机（ADR-034）。
#include "gorc/engine.h"
#include "privacy/privacy_screen.hpp"

namespace gorc::privacy {

bool supported() { return false; }
int show(const std::vector<Cover> &) { return GORC_ERR_NOT_SUPPORTED; }
int hide() { return GORC_ERR_NOT_SUPPORTED; }
bool lockSupported() { return false; }
int lockSession() { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::privacy
