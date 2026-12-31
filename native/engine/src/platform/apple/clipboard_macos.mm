// macOS 的剪贴板（ADR-043、ADR-044）。
// NSPasteboard 自己记着变过多少次，读它不算读取内容，系统不会提示。
// 文件要一个一个写成 URL：AWT 写的是以 0 分隔的一串路径，访达不认。
#include "platform/apple/clipboard_macos.hpp"

#include "clipboard/clipboard.hpp"
#include "gorc/engine.h"

namespace gorc::clipboard {

bool changeCount(int64_t &out) {
    @autoreleasepool {
        out = [NSPasteboard generalPasteboard].changeCount;
        return true;
    }
}

int setFiles(NSPasteboard *pasteboard, const std::vector<std::string> &paths) {
    @autoreleasepool {
        NSMutableArray<NSURL *> *urls = [NSMutableArray arrayWithCapacity:paths.size()];
        for (const std::string &path : paths) {
            NSString *text = [NSString stringWithUTF8String:path.c_str()];
            if (text == nil) return GORC_ERR_INVALID_ARGUMENT;
            [urls addObject:[NSURL fileURLWithPath:text]];
        }
        [pasteboard clearContents];
        return [pasteboard writeObjects:urls] ? GORC_OK : GORC_ERR_INTERNAL;
    }
}

int setFiles(const std::vector<std::string> &paths) { return setFiles([NSPasteboard generalPasteboard], paths); }

}  // namespace gorc::clipboard
