// Windows：系统给每次剪贴板变化编号，不用打开剪贴板就能读到，不会与别的程序抢占。
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include "clipboard/clipboard.hpp"

namespace gorc::clipboard {

bool changeCount(int64_t &out) {
    const DWORD sequence = GetClipboardSequenceNumber();
    // 0 表示没有权限访问当前窗口站的剪贴板。
    if (sequence == 0) return false;
    out = static_cast<int64_t>(sequence);
    return true;
}

}  // namespace gorc::clipboard
