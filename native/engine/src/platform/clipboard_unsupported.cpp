// 手机上由 Kotlin 直接使用系统的剪贴板接口，不经引擎。
#include "clipboard/clipboard.hpp"

namespace gorc::clipboard {

bool changeCount(int64_t &) { return false; }

}  // namespace gorc::clipboard
