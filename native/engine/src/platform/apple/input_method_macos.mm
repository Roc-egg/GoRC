// AWT 的视图收到按键时，不管焦点所在的组件关没关输入法（Component.enableInputMethods），都先交给系统输入法看一遍，只是不理会
// 它的结果。中文输入法因此照样弹出候选条，按键又同时发给了对方。系统按视图的 inputContext 找输入法，返回 nil 就不会
// 找它，按键照常回到 AWT。
#include "platform/apple/input_method_macos.hpp"

#import <AppKit/AppKit.h>
#import <objc/runtime.h>

#include <atomic>

#include "util/log.hpp"

namespace gorc::platform::apple {
namespace {

std::atomic<bool> gBypassed{false};

using InputContext = NSTextInputContext *(*)(NSView *, SEL);
InputContext gSystemInputContext = nullptr;

NSTextInputContext *inputContext(NSView *view, SEL selector) {
    return gBypassed ? nil : gSystemInputContext(view, selector);
}

void overrideInputContext() {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
      const SEL selector = @selector(inputContext);
      Class view = NSClassFromString(@"AWTView");
      if (view == Nil) {
          log::warn("input", "找不到 AWT 的视图，按键仍会经过本机的输入法");
          return;
      }
      gSystemInputContext = reinterpret_cast<InputContext>(class_getMethodImplementation(view, selector));
      class_replaceMethod(view, selector, reinterpret_cast<IMP>(inputContext),
                          method_getTypeEncoding(class_getInstanceMethod(view, selector)));
    });
}

}  // namespace

void bypassInputMethod(bool bypassed) {
    gBypassed = bypassed;
    dispatch_async(dispatch_get_main_queue(), ^{
      overrideInputContext();
    });
}

}  // namespace gorc::platform::apple
