// 还没有输入注入实现的平台（Windows 的 SendInput 在 ADR-023 P4；移动端被控另行规划）：返回 GORC_ERR_NOT_SUPPORTED，
// 主控端据此知道对方只能查看。
#include "gorc/engine.h"
#include "input/input_injector.hpp"

namespace gorc::input {

int permission(bool) { return GORC_ERR_NOT_SUPPORTED; }
int pointer(int, int, int) { return GORC_ERR_NOT_SUPPORTED; }
int wheel(int, int) { return GORC_ERR_NOT_SUPPORTED; }
int key(int, bool, int) { return GORC_ERR_NOT_SUPPORTED; }
int text(const char *) { return GORC_ERR_NOT_SUPPORTED; }
int reset() { return GORC_ERR_NOT_SUPPORTED; }
int setDisplay(int64_t) { return GORC_ERR_NOT_SUPPORTED; }
int obstacle() { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::input
