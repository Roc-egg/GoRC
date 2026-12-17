// macOS 显示器枚举（docs/04 §7）：CoreGraphics 给出 id、位置、像素尺寸与刷新率，名称取 NSScreen.localizedName。
#import <AppKit/AppKit.h>
#import <CoreGraphics/CoreGraphics.h>

#include <cmath>
#include <map>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "video/display.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video {
namespace {

/** 读取显示器名称最多等这么久：NSScreen 应在主线程上用，主线程正忙时宁可不要名称，也不卡住调用方。 */
constexpr int64_t kNameTimeoutNanos = 200 * NSEC_PER_MSEC;

/**
 * 显示器 id → 名称。在主线程上读取 NSScreen；调用方本身在主线程时直接读。
 * 等待超时（主线程没有运行循环，如 ctest）时返回空表：块稍后在主线程执行也只写它自己持有的字典，不会访问已返回的栈。
 */
std::map<CGDirectDisplayID, std::string> screenNames() {
    NSMutableDictionary<NSNumber *, NSString *> *names = [NSMutableDictionary dictionary];
    dispatch_block_t collect = ^{
      for (NSScreen *screen in NSScreen.screens) {
          NSNumber *number = screen.deviceDescription[@"NSScreenNumber"];
          NSString *name = screen.localizedName;
          if (number != nil && name != nil) names[number] = name;
      }
    };
    if (NSThread.isMainThread) {
        collect();
    } else {
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        dispatch_async(dispatch_get_main_queue(), ^{
          collect();
          dispatch_semaphore_signal(done);
        });
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, kNameTimeoutNanos)) != 0) return {};
    }
    std::map<CGDirectDisplayID, std::string> result;
    for (NSNumber *number in names) {
        const char *utf8 = names[number].UTF8String;
        if (utf8 != nullptr) result[number.unsignedIntValue] = utf8;
    }
    return result;
}

}  // namespace

int listDisplays(std::vector<DisplayInfo> &out) {
    @autoreleasepool {
        uint32_t count = 0;
        if (CGGetActiveDisplayList(0, nullptr, &count) != kCGErrorSuccess) return GORC_ERR_INTERNAL;
        std::vector<CGDirectDisplayID> ids(count);
        if (count > 0 && CGGetActiveDisplayList(count, ids.data(), &count) != kCGErrorSuccess) return GORC_ERR_INTERNAL;
        ids.resize(count);
        const auto names = screenNames();
        for (CGDirectDisplayID id : ids) {
            // 镜像组里只留主显示器：被镜像的那块与它画面相同，单独列出没有意义。
            if (CGDisplayMirrorsDisplay(id) != kCGNullDirectDisplay) continue;
            DisplayInfo display;
            display.id = id;
            const CGRect bounds = CGDisplayBounds(id);
            display.x = static_cast<int>(bounds.origin.x);
            display.y = static_cast<int>(bounds.origin.y);
            display.width = static_cast<int>(bounds.size.width);
            display.height = static_cast<int>(bounds.size.height);
            display.refreshRate = kDefaultRefreshRate;
            if (CGDisplayModeRef mode = CGDisplayCopyDisplayMode(id)) {
                display.width = static_cast<int>(CGDisplayModeGetPixelWidth(mode));
                display.height = static_cast<int>(CGDisplayModeGetPixelHeight(mode));
                const long refresh = std::lround(CGDisplayModeGetRefreshRate(mode));
                if (refresh > 0) display.refreshRate = static_cast<int>(refresh);
                CGDisplayModeRelease(mode);
            }
            if (bounds.size.width > 0) {
                display.scalePercent = static_cast<int>(std::lround(display.width * 100.0 / bounds.size.width));
            }
            display.primary = CGDisplayIsMain(id) != 0;
            if (auto name = names.find(id); name != names.end()) display.name = name->second;
            out.push_back(std::move(display));
        }
        return GORC_OK;
    }
}

}  // namespace gorc::video
