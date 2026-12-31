// 手机上由 Kotlin 直接使用系统的剪贴板接口，不经引擎。
#include "clipboard/clipboard.hpp"
#include "gorc/engine.h"

namespace gorc::clipboard {

bool changeCount(int64_t &) { return false; }

int setFiles(const std::vector<std::string> &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::clipboard
