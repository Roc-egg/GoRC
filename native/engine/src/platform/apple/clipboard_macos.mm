// macOS：NSPasteboard 自己记着变过多少次，读它不算读取内容，系统不会提示。
#import <AppKit/AppKit.h>

#include "clipboard/clipboard.hpp"

namespace gorc::clipboard {

bool changeCount(int64_t &out) {
    @autoreleasepool {
        out = [NSPasteboard generalPasteboard].changeCount;
        return true;
    }
}

}  // namespace gorc::clipboard
