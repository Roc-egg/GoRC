// Windows：系统给每次剪贴板变化编号，不用打开剪贴板就能读到，不会与别的程序抢占。
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include "clipboard/clipboard.hpp"
#include "gorc/engine.h"

namespace gorc::clipboard {

bool changeCount(int64_t &out) {
    // 开机后还没有人复制过东西时就是 0；没有权限访问剪贴板时也是 0，那时反正读不到内容，不用区分。
    out = static_cast<int64_t>(GetClipboardSequenceNumber());
    return true;
}

int setFiles(const std::vector<std::string> &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::clipboard
