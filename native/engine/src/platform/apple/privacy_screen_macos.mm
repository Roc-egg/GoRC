// macOS 隐私屏（docs/01 §8.4、ADR-034）：每块显示器上盖一个无边框窗口，层级在菜单栏、程序坞、全屏应用与调度中心之上；
// 鼠标事件穿过它，对方注入的点击照常落到下面的窗口。
//
// 主控端看不到它，靠采集时按窗口编号排除：窗口先以几乎透明的样子出现、拿到编号，采集的过滤器更新完才变为不透明，
// 所以画面里不会闪一下。更新不了过滤器就放弃，宁可不盖也不能让主控端对着一块隐私屏。
#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#include <dlfcn.h>

#include <map>
#include <mutex>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "platform/apple/privacy_screen_macos.hpp"
#include "privacy/privacy_screen.hpp"
#include "util/log.hpp"

namespace gorc::privacy {
namespace {

constexpr const char *kTag = "privacy";
/** 完全透明的窗口可能不被算作“在屏幕上”，采集的内容列表里就找不到它。 */
constexpr CGFloat kAlmostTransparent = 0.01;
/** 等主线程的上限：主线程正忙时返回失败，不卡住会话。 */
constexpr int64_t kMainThreadTimeout = 5 * NSEC_PER_SEC;

std::mutex callMutex;  // 串行 show 与 hide
std::mutex windowsMutex;
std::vector<CGWindowID> windowNumbers;  // windowsMutex 保护

// 以下只在主线程上读写。
std::map<CGDirectDisplayID, NSWindow *> covers;
NSTimer *raiseTimer = nil;

/** 在主线程上执行并等它完成；超时返回 false（块稍后仍会执行，所以只能用自己持有的数据）。 */
bool runOnMain(dispatch_block_t body) {
    if (NSThread.isMainThread) {
        body();
        return true;
    }
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    dispatch_async(dispatch_get_main_queue(), ^{
      body();
      dispatch_semaphore_signal(done);
    });
    return dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, kMainThreadTimeout)) == 0;
}

NSInteger coverLevel() { return CGShieldingWindowLevel(); }

/**
 * “正在被控制 · 断开”的浮条必须始终看得见（docs/01 §3）：它是 AWT 的置顶窗口（浮动层级），比隐私屏低，这里抬到上面。
 * 浮条、确认窗口可能在隐私屏之后才出现，所以定时检查。
 */
void raiseOwnFloatingWindows(bool raise) {
    for (NSWindow *window in NSApp.windows) {
        const NSInteger from = raise ? NSFloatingWindowLevel : coverLevel() + 1;
        if (window.level != from) continue;
        window.level = raise ? coverLevel() + 1 : NSFloatingWindowLevel;
        if (raise && window.visible) [window orderFrontRegardless];
    }
}

NSScreen *screenOf(CGDirectDisplayID display) {
    for (NSScreen *screen in NSScreen.screens) {
        if ([screen.deviceDescription[@"NSScreenNumber"] unsignedIntValue] == display) return screen;
    }
    return nil;
}

id createImage(const Cover &cover) {
    const size_t stride = static_cast<size_t>(cover.width) * 4;
    NSData *pixels = [NSData dataWithBytes:cover.bgra length:stride * static_cast<size_t>(cover.height)];
    CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)pixels);
    CGColorSpaceRef colors = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGImageRef image = CGImageCreate(static_cast<size_t>(cover.width), static_cast<size_t>(cover.height), 8, 32, stride, colors,
                                     static_cast<CGBitmapInfo>(kCGBitmapByteOrder32Little) |
                                         static_cast<CGBitmapInfo>(kCGImageAlphaNoneSkipFirst),
                                     provider, nullptr, true, kCGRenderingIntentDefault);
    CGColorSpaceRelease(colors);
    CGDataProviderRelease(provider);
    return CFBridgingRelease(image);
}

NSWindow *createWindow(NSScreen *screen) {
    NSWindow *window = [[NSWindow alloc] initWithContentRect:screen.frame
                                                   styleMask:NSWindowStyleMaskBorderless
                                                     backing:NSBackingStoreBuffered
                                                       defer:NO];
    window.releasedWhenClosed = NO;
    window.level = coverLevel();
    window.backgroundColor = NSColor.blackColor;
    window.opaque = NO;
    window.hasShadow = NO;
    window.ignoresMouseEvents = YES;
    window.animationBehavior = NSWindowAnimationBehaviorNone;
    window.collectionBehavior = NSWindowCollectionBehaviorCanJoinAllSpaces | NSWindowCollectionBehaviorStationary |
                                NSWindowCollectionBehaviorIgnoresCycle | NSWindowCollectionBehaviorFullScreenAuxiliary;
    // 其他截屏、录屏软件也不该录到它；GoRC 自己的采集靠窗口编号排除，新系统上这个属性对 ScreenCaptureKit 不起作用。
    window.sharingType = NSWindowSharingNone;
    window.contentView.wantsLayer = YES;
    window.alphaValue = kAlmostTransparent;
    return window;
}

void publishWindowNumbers() {
    std::lock_guard<std::mutex> lock(windowsMutex);
    windowNumbers.clear();
    for (const auto &entry : covers) windowNumbers.push_back(static_cast<CGWindowID>(entry.second.windowNumber));
}

void closeAll() {
    [raiseTimer invalidate];
    raiseTimer = nil;
    raiseOwnFloatingWindows(false);
    for (const auto &entry : covers) [entry.second close];
    covers.clear();
    publishWindowNumbers();
}

}  // namespace

namespace apple {

std::vector<CGWindowID> coverWindows() {
    std::lock_guard<std::mutex> lock(windowsMutex);
    return windowNumbers;
}

}  // namespace apple

bool supported() { return true; }

int show(const std::vector<Cover> &requested) {
    std::lock_guard<std::mutex> serial(callMutex);
    @autoreleasepool {
        NSMutableDictionary<NSNumber *, id> *images = [NSMutableDictionary dictionary];
        for (const Cover &cover : requested) {
            const CGDirectDisplayID display =
                cover.displayId == 0 ? CGMainDisplayID() : static_cast<CGDirectDisplayID>(cover.displayId);
            id image = createImage(cover);
            if (image == nil) return GORC_ERR_INTERNAL;
            images[@(display)] = image;
        }
        const bool prepared = runOnMain(^{
          [NSApplication sharedApplication];
          for (auto it = covers.begin(); it != covers.end();) {
              if (images[@(it->first)] != nil && screenOf(it->first) != nil) {
                  ++it;
                  continue;
              }
              [it->second close];
              it = covers.erase(it);
          }
          for (NSNumber *display in images) {
              NSScreen *screen = screenOf(display.unsignedIntValue);
              if (screen == nil) continue;  // 刚被拔掉
              NSWindow *window = covers[display.unsignedIntValue];
              if (window == nil) {
                  window = createWindow(screen);
                  covers[display.unsignedIntValue] = window;
              }
              [window setFrame:screen.frame display:NO];
              [CATransaction begin];
              [CATransaction setDisableActions:YES];
              window.contentView.layer.contentsGravity = kCAGravityResize;
              window.contentView.layer.contents = images[display];
              [CATransaction commit];
              [window orderFrontRegardless];
          }
          publishWindowNumbers();
        });
        if (!prepared || apple::coverWindows().empty() || !video::apple::refreshCaptureFilters()) {
            log::warn(kTag, "无法把隐私屏排除在采集之外，不显示");
            runOnMain(^{
              closeAll();
            });
            return GORC_ERR_INTERNAL;
        }
        runOnMain(^{
          for (const auto &entry : covers) entry.second.alphaValue = 1;
          raiseOwnFloatingWindows(true);
          if (raiseTimer == nil) {
              raiseTimer = [NSTimer timerWithTimeInterval:0.5
                                                  repeats:YES
                                                    block:^(NSTimer *) {
                                                      raiseOwnFloatingWindows(true);
                                                    }];
              [NSRunLoop.mainRunLoop addTimer:raiseTimer forMode:NSRunLoopCommonModes];
          }
        });
        return GORC_OK;
    }
}

int hide() {
    std::lock_guard<std::mutex> serial(callMutex);
    return runOnMain(^{
             closeAll();
           })
               ? GORC_OK
               : GORC_ERR_TIMEOUT;
}

bool lockSupported() { return true; }

int lockSession() {
    // 系统没有公开的锁屏接口；这个函数与“苹果菜单 → 锁定屏幕”走的是同一条路，各版本一直都在，找不到就如实返回失败。
    void *library = dlopen("/System/Library/PrivateFrameworks/login.framework/Versions/Current/login", RTLD_LAZY);
    if (library == nullptr) return GORC_ERR_NOT_SUPPORTED;
    auto lock = reinterpret_cast<int (*)()>(dlsym(library, "SACLockScreenImmediate"));
    if (lock == nullptr) return GORC_ERR_NOT_SUPPORTED;
    return lock() == 0 ? GORC_OK : GORC_ERR_INTERNAL;
}

}  // namespace gorc::privacy
