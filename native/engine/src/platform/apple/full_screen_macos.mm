// 菜单栏在全屏时怎么显示，由窗口代理的 window:willUseFullScreenPresentationOptions: 在进入全屏时决定。窗口的代理是
// AWT 自己的类，没有实现这个方法，这里在运行时补上。不能只在“已进入全屏”的通知里改应用的 presentationOptions：
// 系统发完通知还会按代理的回答再设一次，刚改的就被盖掉了（2026-12-28 实测）。进入全屏以后再变时才直接改。
#include "platform/apple/full_screen_macos.hpp"

#import <AppKit/AppKit.h>
#import <objc/runtime.h>

#include <atomic>
#include <string>

#include "util/log.hpp"

/** 记在小窗口上：它贴着谁的上边。 */
@interface GoRCTopEdge : NSObject
@property(nonatomic, weak) NSWindow *owner;
@end

@implementation GoRCTopEdge
@end

namespace gorc::platform::apple {
namespace {

constexpr const char *kTag = "fullscreen";

// 只在主线程上写；gFullScreen 别的线程也读。
bool gHidden = false;
std::atomic<bool> gFullScreen{false};

// 菜单栏隐藏要求 Dock 也隐藏，否则系统不接受。
constexpr NSApplicationPresentationOptions kHiddenOptions =
    NSApplicationPresentationFullScreen | NSApplicationPresentationHideMenuBar | NSApplicationPresentationHideDock;

NSApplicationPresentationOptions optionsForFullScreen(id, SEL, NSWindow *, NSApplicationPresentationOptions proposed) {
    return gHidden ? kHiddenOptions : proposed;
}

// JDK 以后自己实现了这个方法时不去动它，只靠 apply()。
void answerForDelegate(NSWindow *window) {
    id<NSWindowDelegate> delegate = window.delegate;
    const SEL selector = @selector(window:willUseFullScreenPresentationOptions:);
    if (delegate == nil || [delegate respondsToSelector:selector]) return;
    if (!class_addMethod(object_getClass(delegate), selector, reinterpret_cast<IMP>(optionsForFullScreen), "Q@:@Q")) return;
    // 窗口在设置代理时就记下了它实现哪些方法，重新设一次才会来问。
    window.delegate = nil;
    window.delegate = delegate;
}

void apply() {
    NSApplicationPresentationOptions options = NSApplicationPresentationDefault;
    if (gFullScreen) {
        // 全屏时不能设回 Default（系统会忽略），要明确写成系统平时的“碰到边上才出来”。
        options = gHidden ? kHiddenOptions
                          : NSApplicationPresentationFullScreen | NSApplicationPresentationAutoHideMenuBar |
                                NSApplicationPresentationAutoHideDock;
    }
    if (NSApp.presentationOptions == options) return;
    @try {
        NSApp.presentationOptions = options;
        log::info(kTag, std::string("全屏：") + (gFullScreen ? "是" : "否") + "，系统菜单栏：" + (NSMenu.menuBarVisible ? "可见" : "收起"));
    } @catch (NSException *exception) {
        // 组合不被接受时抛异常；菜单栏照旧滑出，不影响会话。
        log::warn(kTag, std::string("系统不接受菜单栏的设置：") + exception.reason.UTF8String);
    }
}

void observe() {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
      NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
      [center addObserverForName:NSWindowDidEnterFullScreenNotification
                          object:nil
                           queue:nil
                      usingBlock:^(NSNotification *) {
                        gFullScreen = true;
                        apply();
                      }];
      [center addObserverForName:NSWindowDidExitFullScreenNotification
                          object:nil
                           queue:nil
                      usingBlock:^(NSNotification *) {
                        gFullScreen = false;
                        apply();
                      }];
      gFullScreen = (NSApp.currentSystemPresentationOptions & NSApplicationPresentationFullScreen) != 0 ||
                    (NSApp.presentationOptions & NSApplicationPresentationFullScreen) != 0;
    });
}

// 系统每次摆放显示着的窗口都会问 constrainFrameRect:toScreen:。AWT 的窗口类没有重写它，在运行时补上，没有记过
// GoRCTopEdge 的窗口仍按原来的规则。不能改用更高的窗口层级来躲开：主窗口拿到焦点时 AWT 会把层级设回去。
using Constrain = NSRect (*)(NSWindow *, SEL, NSRect, NSScreen *);
Constrain gSystemConstrain = nullptr;
const char kTopEdgeKey = 0;

NSRect constrainToTopEdge(NSWindow *window, SEL selector, NSRect frame, NSScreen *screen) {
    GoRCTopEdge *edge = objc_getAssociatedObject(window, &kTopEdgeKey);
    NSWindow *owner = edge.owner;
    if (owner == nil) return gSystemConstrain(window, selector, frame, screen);
    frame.origin.y = NSMaxY(owner.frame) - NSHeight(frame);
    return frame;
}

void overrideConstrain(Class windowClass) {
    const SEL selector = @selector(constrainFrameRect:toScreen:);
    const IMP current = class_getMethodImplementation(windowClass, selector);
    if (current == reinterpret_cast<IMP>(constrainToTopEdge)) return;
    gSystemConstrain = reinterpret_cast<Constrain>(current);
    class_replaceMethod(windowClass, selector, reinterpret_cast<IMP>(constrainToTopEdge),
                        method_getTypeEncoding(class_getInstanceMethod(windowClass, selector)));
}

// 指针来自 Java，到主线程时窗口可能已经关掉，只在现有的窗口里找。
NSWindow *existingWindow(const void *pointer) {
    for (NSWindow *window in NSApp.windows) {
        if ((__bridge const void *)window == pointer) return window;
    }
    return nil;
}

}  // namespace

bool fullScreenSettled() { return gFullScreen; }

void stickToTopOf(void *window, void *owner) {
    dispatch_async(dispatch_get_main_queue(), ^{
      NSWindow *target = existingWindow(window);
      NSWindow *above = existingWindow(owner);
      if (target == nil || above == nil) return;
      GoRCTopEdge *edge = [[GoRCTopEdge alloc] init];
      edge.owner = above;
      objc_setAssociatedObject(target, &kTopEdgeKey, edge, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
      overrideConstrain(target.class);
      // 已经被挪下来的，现在挪回去。
      [target setFrame:[target constrainFrameRect:target.frame toScreen:target.screen] display:YES];
    });
}

void hideMenuBarInFullScreen(bool hidden) {
    dispatch_async(dispatch_get_main_queue(), ^{
      observe();
      gHidden = hidden;
      for (NSWindow *window in NSApp.windows) answerForDelegate(window);
      if (gFullScreen) apply();
    });
}

}  // namespace gorc::platform::apple
