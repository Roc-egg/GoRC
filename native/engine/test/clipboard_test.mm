// 复制的文件写进剪贴板后，访达与别的应用读得到（ADR-044）。用单独的剪贴板，不碰系统的那一个。
#import <AppKit/AppKit.h>

#include <cstdio>
#include <string>

#include "gorc/engine.h"
#include "platform/apple/clipboard_macos.hpp"

namespace {

int failures = 0;

void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "通过" : "失败", what);
    if (!ok) ++failures;
}

}  // namespace

int main() {
    @autoreleasepool {
        NSPasteboard *pasteboard = [NSPasteboard pasteboardWithUniqueName];
        NSString *folder = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSUUID UUID].UUIDString];
        NSFileManager *manager = [NSFileManager defaultManager];
        [manager createDirectoryAtPath:folder withIntermediateDirectories:YES attributes:nil error:nil];
        NSArray<NSString *> *names = @[ @"会议 记录 #1.txt", @"子文件夹" ];
        NSString *file = [folder stringByAppendingPathComponent:names[0]];
        NSString *inner = [folder stringByAppendingPathComponent:names[1]];
        [@"内容" writeToFile:file atomically:YES encoding:NSUTF8StringEncoding error:nil];
        [manager createDirectoryAtPath:inner withIntermediateDirectories:YES attributes:nil error:nil];

        [pasteboard setString:@"原来的" forType:NSPasteboardTypeString];
        const NSInteger before = pasteboard.changeCount;
        const std::vector<std::string> paths = {file.UTF8String, inner.UTF8String};
        check(gorc::clipboard::setFiles(pasteboard, paths) == GORC_OK, "写得进去");
        check(pasteboard.changeCount != before, "剪贴板变了");

        NSArray<NSURL *> *urls = [pasteboard readObjectsForClasses:@[ [NSURL class] ]
                                                           options:@{NSPasteboardURLReadingFileURLsOnlyKey : @YES}];
        check(urls.count == 2, "两项都在");
        check(urls.count == 2 && [urls[0].lastPathComponent isEqualToString:names[0]] && [manager fileExistsAtPath:urls[0].path],
              "名字里的空格与井号没有弄错");
        // 较早的程序（包括 AWT 自己）读这一种，由系统替我们转换。
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        NSArray *legacy = [pasteboard propertyListForType:NSFilenamesPboardType];
#pragma clang diagnostic pop
        check([legacy isKindOfClass:[NSArray class]] && legacy.count == 2, "较早的程序也读得到");

        [pasteboard releaseGlobally];
        [manager removeItemAtPath:folder error:nil];
    }
    return failures == 0 ? 0 : 1;
}
