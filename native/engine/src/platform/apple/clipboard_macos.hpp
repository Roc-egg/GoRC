// 写哪一个剪贴板由调用方给出：测试用单独的，不碰用户正在用的那一个。
#pragma once

#import <AppKit/AppKit.h>

#include <string>
#include <vector>

namespace gorc::clipboard {

int setFiles(NSPasteboard *pasteboard, const std::vector<std::string> &paths);

}  // namespace gorc::clipboard
