// macOS 输入注入（engine.h 的 gorc_input_*，ADR-023 P3）：CGEvent 投递到 HID 层，应用看到的与本机键鼠相同。
//
// - 需要“辅助功能”授权；未授权时 CGEventPost 静默丢弃，授权状态由 gorc_input_permission 查询并引导开启。
// - 坐标映射到正在看的显示器（gorc_input_set_display，默认主显示器），与 ScreenCaptureKit 采集的显示器一致
//   （video_source_macos.mm）；那块显示器被拔掉时退回主显示器。
// - 引擎自己记录按下的按钮与按键：按住按钮时的移动注入为拖动，双击按系统双击间隔计数，会话结束时全部抬起。
// - 修饰键按主控端给出的位图写进每个事件的 flags，Cmd+点击、Shift+滚轮等组合才能被应用识别。
#include "input/input_injector.hpp"

#import <AppKit/AppKit.h>
#import <ApplicationServices/ApplicationServices.h>
#import <Carbon/Carbon.h>

#include <algorithm>
#include <array>
#include <bitset>
#include <cmath>
#include <mutex>
#include <vector>

#include "gorc/engine.h"

namespace gorc::input {
namespace {

/** 一格滚轮（120）对应的像素数。macOS 没有“每格几行”的统一设置，这个值按常见应用的手感取，后续按实测调优。 */
constexpr int kPixelsPerNotch = 40;
/** 双击判定的最大移动距离（点）。 */
constexpr double kDoubleClickSlop = 4.0;
/** CGEventKeyboardSetUnicodeString 单个事件能带的 UTF-16 单元数（系统上限 20）。 */
constexpr size_t kUnicodeChunk = 20;
constexpr int kButtonCount = 5;
constexpr CGKeyCode kNoKey = 0xFFFF;

/** USB HID 键盘页（0x07）用法码 → macOS 虚拟键码；没有对应键的为 kNoKey。 */
const std::array<CGKeyCode, 256> &hidToKeyCode() {
    static const std::array<CGKeyCode, 256> table = [] {
        std::array<CGKeyCode, 256> map{};
        map.fill(kNoKey);
        const CGKeyCode letters[] = {kVK_ANSI_A, kVK_ANSI_B, kVK_ANSI_C, kVK_ANSI_D, kVK_ANSI_E, kVK_ANSI_F, kVK_ANSI_G,
                                     kVK_ANSI_H, kVK_ANSI_I, kVK_ANSI_J, kVK_ANSI_K, kVK_ANSI_L, kVK_ANSI_M, kVK_ANSI_N,
                                     kVK_ANSI_O, kVK_ANSI_P, kVK_ANSI_Q, kVK_ANSI_R, kVK_ANSI_S, kVK_ANSI_T, kVK_ANSI_U,
                                     kVK_ANSI_V, kVK_ANSI_W, kVK_ANSI_X, kVK_ANSI_Y, kVK_ANSI_Z};
        for (size_t i = 0; i < std::size(letters); ++i) map[0x04 + i] = letters[i];
        const CGKeyCode digits[] = {kVK_ANSI_1, kVK_ANSI_2, kVK_ANSI_3, kVK_ANSI_4, kVK_ANSI_5,
                                    kVK_ANSI_6, kVK_ANSI_7, kVK_ANSI_8, kVK_ANSI_9, kVK_ANSI_0};
        for (size_t i = 0; i < std::size(digits); ++i) map[0x1E + i] = digits[i];
        map[0x28] = kVK_Return;
        map[0x29] = kVK_Escape;
        map[0x2A] = kVK_Delete;  // Backspace
        map[0x2B] = kVK_Tab;
        map[0x2C] = kVK_Space;
        map[0x2D] = kVK_ANSI_Minus;
        map[0x2E] = kVK_ANSI_Equal;
        map[0x2F] = kVK_ANSI_LeftBracket;
        map[0x30] = kVK_ANSI_RightBracket;
        map[0x31] = kVK_ANSI_Backslash;
        map[0x32] = kVK_ANSI_Backslash;  // 非美式键盘的 #~，Mac 键盘上同一位置
        map[0x33] = kVK_ANSI_Semicolon;
        map[0x34] = kVK_ANSI_Quote;
        map[0x35] = kVK_ANSI_Grave;
        map[0x36] = kVK_ANSI_Comma;
        map[0x37] = kVK_ANSI_Period;
        map[0x38] = kVK_ANSI_Slash;
        map[0x39] = kVK_CapsLock;
        const CGKeyCode functionKeys[] = {kVK_F1, kVK_F2, kVK_F3, kVK_F4,  kVK_F5,  kVK_F6,
                                          kVK_F7, kVK_F8, kVK_F9, kVK_F10, kVK_F11, kVK_F12};
        for (size_t i = 0; i < std::size(functionKeys); ++i) map[0x3A + i] = functionKeys[i];
        // PrintScreen / ScrollLock / Pause 在 Mac 键盘上的惯例位置是 F13–F15。
        map[0x46] = kVK_F13;
        map[0x47] = kVK_F14;
        map[0x48] = kVK_F15;
        map[0x49] = kVK_Help;  // Insert
        map[0x4A] = kVK_Home;
        map[0x4B] = kVK_PageUp;
        map[0x4C] = kVK_ForwardDelete;
        map[0x4D] = kVK_End;
        map[0x4E] = kVK_PageDown;
        map[0x4F] = kVK_RightArrow;
        map[0x50] = kVK_LeftArrow;
        map[0x51] = kVK_DownArrow;
        map[0x52] = kVK_UpArrow;
        map[0x53] = kVK_ANSI_KeypadClear;  // NumLock
        map[0x54] = kVK_ANSI_KeypadDivide;
        map[0x55] = kVK_ANSI_KeypadMultiply;
        map[0x56] = kVK_ANSI_KeypadMinus;
        map[0x57] = kVK_ANSI_KeypadPlus;
        map[0x58] = kVK_ANSI_KeypadEnter;
        const CGKeyCode keypad[] = {kVK_ANSI_Keypad1, kVK_ANSI_Keypad2, kVK_ANSI_Keypad3,
                                    kVK_ANSI_Keypad4, kVK_ANSI_Keypad5, kVK_ANSI_Keypad6,
                                    kVK_ANSI_Keypad7, kVK_ANSI_Keypad8, kVK_ANSI_Keypad9};
        for (size_t i = 0; i < std::size(keypad); ++i) map[0x59 + i] = keypad[i];
        map[0x62] = kVK_ANSI_Keypad0;
        map[0x63] = kVK_ANSI_KeypadDecimal;
        map[0x64] = kVK_ISO_Section;
        map[0x67] = kVK_ANSI_KeypadEquals;
        const CGKeyCode highFunctionKeys[] = {kVK_F13, kVK_F14, kVK_F15, kVK_F16, kVK_F17, kVK_F18, kVK_F19, kVK_F20};
        for (size_t i = 0; i < std::size(highFunctionKeys); ++i) map[0x68 + i] = highFunctionKeys[i];
        map[0x7F] = kVK_Mute;
        map[0x80] = kVK_VolumeUp;
        map[0x81] = kVK_VolumeDown;
        map[0x87] = kVK_JIS_Underscore;
        map[0x89] = kVK_JIS_Yen;
        map[0x90] = kVK_JIS_Kana;
        map[0x91] = kVK_JIS_Eisu;
        map[0xE0] = kVK_Control;
        map[0xE1] = kVK_Shift;
        map[0xE2] = kVK_Option;
        map[0xE3] = kVK_Command;
        map[0xE4] = kVK_RightControl;
        map[0xE5] = kVK_RightShift;
        map[0xE6] = kVK_RightOption;
        map[0xE7] = kVK_RightCommand;
        return map;
    }();
    return table;
}

/**
 * 协议修饰键位图（docs/03 §9.3：bit0–3 左 Ctrl/Shift/Alt/Meta，bit4–7 右侧）→ CGEventFlags。
 * 同时写入区分左右的设备位（IOLLEvent.h 的 NX_DEVICE*KEYMASK），个别应用靠它区分左右修饰键。
 */
CGEventFlags flagsFor(int modifiers) {
    struct Bit {
        int bit;
        CGEventFlags generic;
        CGEventFlags device;
    };
    static constexpr Bit kBits[] = {
        {0, kCGEventFlagMaskControl, 0x00000001},    // NX_DEVICELCTLKEYMASK
        {1, kCGEventFlagMaskShift, 0x00000002},      // NX_DEVICELSHIFTKEYMASK
        {2, kCGEventFlagMaskAlternate, 0x00000020},  // NX_DEVICELALTKEYMASK
        {3, kCGEventFlagMaskCommand, 0x00000008},    // NX_DEVICELCMDKEYMASK
        {4, kCGEventFlagMaskControl, 0x00002000},    // NX_DEVICERCTLKEYMASK
        {5, kCGEventFlagMaskShift, 0x00000004},      // NX_DEVICERSHIFTKEYMASK
        {6, kCGEventFlagMaskAlternate, 0x00000040},  // NX_DEVICERALTKEYMASK
        {7, kCGEventFlagMaskCommand, 0x00000010},    // NX_DEVICERCMDKEYMASK
    };
    CGEventFlags flags = 0;
    for (const Bit &entry : kBits) {
        if ((modifiers & (1 << entry.bit)) != 0) flags |= entry.generic | entry.device;
    }
    return flags;
}

struct ButtonEvents {
    CGEventType down;
    CGEventType up;
    CGEventType dragged;
    CGMouseButton button;
};

/** 协议按钮位序（左、右、中、后退、前进）→ CGEvent 类型；后三个都是 “other” 按钮，用按钮号区分。 */
ButtonEvents buttonEvents(int index) {
    switch (index) {
        case 0:
            return {kCGEventLeftMouseDown, kCGEventLeftMouseUp, kCGEventLeftMouseDragged, kCGMouseButtonLeft};
        case 1:
            return {kCGEventRightMouseDown, kCGEventRightMouseUp, kCGEventRightMouseDragged, kCGMouseButtonRight};
        default:
            return {kCGEventOtherMouseDown, kCGEventOtherMouseUp, kCGEventOtherMouseDragged,
                    static_cast<CGMouseButton>(index)};
    }
}

class Injector {
public:
    int pointer(int x, int y, int buttons) {
        std::lock_guard<std::mutex> lock(mutex_);
        const CGPoint target = toGlobal(x, y);
        const bool moved = !hasPosition_ || target.x != position_.x || target.y != position_.y;
        position_ = target;
        hasPosition_ = true;
        // 先以原来的按钮状态移动（按住时是拖动），再在新位置上逐个处理按下、抬起。
        if (moved) postMove();
        const int changed = buttons ^ buttons_;
        for (int index = 0; index < kButtonCount; ++index) {
            const int bit = 1 << index;
            if ((changed & bit) == 0) continue;
            const bool pressed = (buttons & bit) != 0;
            if (pressed) {
                buttons_ |= bit;
            } else {
                buttons_ &= ~bit;
            }
            postButton(index, pressed);
        }
        return GORC_OK;
    }

    int wheel(int deltaX, int deltaY) {
        std::lock_guard<std::mutex> lock(mutex_);
        // 累计不足一个像素的余量，触控板的细小滚动不会被取整吃掉。
        wheelRemainderX_ += deltaX * kPixelsPerNotch;
        wheelRemainderY_ += deltaY * kPixelsPerNotch;
        const int pixelsX = wheelRemainderX_ / 120;
        const int pixelsY = wheelRemainderY_ / 120;
        wheelRemainderX_ -= pixelsX * 120;
        wheelRemainderY_ -= pixelsY * 120;
        if (pixelsX == 0 && pixelsY == 0) return GORC_OK;
        // CGEvent 的 wheel1 正值向上；wheel2 正值向左，与协议（正值向右）相反。
        CGEventRef event = CGEventCreateScrollWheelEvent2(source(), kCGScrollEventUnitPixel, 2, pixelsY, -pixelsX, 0);
        if (event == nullptr) return GORC_ERR_INTERNAL;
        CGEventSetFlags(event, flagsFor(modifiers_));
        post(event);
        return GORC_OK;
    }

    int key(int usage, bool pressed, int modifiers) {
        const CGKeyCode code = usage < 256 ? hidToKeyCode()[static_cast<size_t>(usage)] : kNoKey;
        if (code == kNoKey) return GORC_ERR_NOT_FOUND;
        std::lock_guard<std::mutex> lock(mutex_);
        modifiers_ = modifiers & 0xFF;
        const bool repeat = pressed && keysDown_.test(code);
        CGEventRef event = CGEventCreateKeyboardEvent(source(), code, pressed);
        if (event == nullptr) return GORC_ERR_INTERNAL;
        CGEventSetFlags(event, flagsFor(modifiers_));
        if (repeat) CGEventSetIntegerValueField(event, kCGKeyboardEventAutorepeat, 1);
        post(event);
        keysDown_.set(code, pressed);
        return GORC_OK;
    }

    int text(const char *utf8) {
        NSString *string = [NSString stringWithUTF8String:utf8];
        if (string == nil) return GORC_ERR_INVALID_ARGUMENT;
        std::lock_guard<std::mutex> lock(mutex_);
        const NSUInteger length = string.length;
        NSUInteger offset = 0;
        while (offset < length) {
            NSUInteger count = std::min<NSUInteger>(kUnicodeChunk, length - offset);
            // 不把代理对拆到两个事件里。
            if (offset + count < length && CFStringIsSurrogateHighCharacter([string characterAtIndex:offset + count - 1])) {
                --count;
            }
            std::array<UniChar, kUnicodeChunk> chunk{};
            [string getCharacters:chunk.data() range:NSMakeRange(offset, count)];
            for (const bool down : {true, false}) {
                CGEventRef event = CGEventCreateKeyboardEvent(source(), 0, down);
                if (event == nullptr) return GORC_ERR_INTERNAL;
                // 文本不受此刻按着的修饰键影响。
                CGEventSetFlags(event, 0);
                CGEventKeyboardSetUnicodeString(event, count, chunk.data());
                post(event);
            }
            offset += count;
        }
        return GORC_OK;
    }

    int reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        modifiers_ = 0;
        for (int index = 0; index < kButtonCount; ++index) {
            const int bit = 1 << index;
            if ((buttons_ & bit) == 0) continue;
            buttons_ &= ~bit;
            postButton(index, false);
        }
        for (size_t code = 0; code < keysDown_.size(); ++code) {
            if (!keysDown_.test(code)) continue;
            CGEventRef event = CGEventCreateKeyboardEvent(source(), static_cast<CGKeyCode>(code), false);
            if (event == nullptr) continue;
            CGEventSetFlags(event, 0);
            post(event);
        }
        keysDown_.reset();
        wheelRemainderX_ = 0;
        wheelRemainderY_ = 0;
        clickCount_ = 0;
        return GORC_OK;
    }

private:
    /** 事件源：本地事件抑制间隔设为 0，注入期间本机用户的键鼠照常可用（被控端随时可以接管）。 */
    static CGEventSourceRef source() {
        static CGEventSourceRef shared = [] {
            CGEventSourceRef created = CGEventSourceCreate(kCGEventSourceStateHIDSystemState);
            if (created != nullptr) CGEventSourceSetLocalEventsSuppressionInterval(created, 0);
            return created;
        }();
        return shared;
    }

    static void post(CGEventRef event) {
        CGEventPost(kCGHIDEventTap, event);
        CFRelease(event);
    }

public:
    /** 0 表示主显示器；显示器不存在时返回 NOT_FOUND，映射不变。 */
    int setDisplay(int64_t displayId) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (displayId < 0 || displayId > UINT32_MAX) return GORC_ERR_NOT_FOUND;
        const auto target = static_cast<CGDirectDisplayID>(displayId);
        if (target != kCGNullDirectDisplay && !isActive(target)) return GORC_ERR_NOT_FOUND;
        display_ = target;
        // 同一组归一化坐标在另一块显示器上是另一个位置：下一次指针事件一定要移动。
        hasPosition_ = false;
        return GORC_OK;
    }

private:
    /** CGDisplayIsActive 对不存在的 id 也可能返回真，以活动显示器列表为准。 */
    static bool isActive(CGDirectDisplayID id) {
        uint32_t count = 0;
        if (CGGetActiveDisplayList(0, nullptr, &count) != kCGErrorSuccess || count == 0) return false;
        std::vector<CGDirectDisplayID> ids(count);
        if (CGGetActiveDisplayList(count, ids.data(), &count) != kCGErrorSuccess) return false;
        return std::find(ids.begin(), ids.begin() + count, id) != ids.begin() + count;
    }

    // 每个指针事件都要算：不查显示器列表，被拔掉的显示器 CGDisplayBounds 为空矩形，此时退回主显示器。
    CGPoint toGlobal(int x, int y) const {
        CGRect bounds = display_ != kCGNullDirectDisplay ? CGDisplayBounds(display_) : CGRectNull;
        if (CGRectIsNull(bounds) || CGRectIsEmpty(bounds)) bounds = CGDisplayBounds(CGMainDisplayID());
        const double width = std::max(0.0, bounds.size.width - 1);
        const double height = std::max(0.0, bounds.size.height - 1);
        return CGPointMake(bounds.origin.x + std::round(x * width / kCoordinateMax),
                           bounds.origin.y + std::round(y * height / kCoordinateMax));
    }

    void postMove() {
        CGEventType type = kCGEventMouseMoved;
        CGMouseButton button = kCGMouseButtonLeft;
        for (int index = 0; index < kButtonCount; ++index) {
            if ((buttons_ & (1 << index)) == 0) continue;
            const ButtonEvents events = buttonEvents(index);
            type = events.dragged;
            button = events.button;
            break;
        }
        CGEventRef event = CGEventCreateMouseEvent(source(), type, position_, button);
        if (event == nullptr) return;
        CGEventSetFlags(event, flagsFor(modifiers_));
        post(event);
    }

    void postButton(int index, bool pressed) {
        const ButtonEvents events = buttonEvents(index);
        if (pressed) {
            const double now = CFAbsoluteTimeGetCurrent();
            const bool sameClick = index == clickButton_ && now - clickTime_ <= NSEvent.doubleClickInterval &&
                                   std::hypot(position_.x - clickPosition_.x, position_.y - clickPosition_.y) <=
                                       kDoubleClickSlop;
            clickCount_ = sameClick ? clickCount_ + 1 : 1;
            clickButton_ = index;
            clickTime_ = now;
            clickPosition_ = position_;
        }
        CGEventRef event = CGEventCreateMouseEvent(source(), pressed ? events.down : events.up, position_, events.button);
        if (event == nullptr) return;
        CGEventSetIntegerValueField(event, kCGMouseEventButtonNumber, index);
        // 抬起事件带与按下相同的点击计数，应用才会把它识别为双击、三击。
        CGEventSetIntegerValueField(event, kCGMouseEventClickState, index == clickButton_ ? std::max(clickCount_, 1) : 1);
        CGEventSetFlags(event, flagsFor(modifiers_));
        post(event);
    }

    std::mutex mutex_;
    CGDirectDisplayID display_ = kCGNullDirectDisplay;  // 坐标映射的显示器，空为主显示器
    CGPoint position_{};
    bool hasPosition_ = false;
    int buttons_ = 0;
    int modifiers_ = 0;
    std::bitset<128> keysDown_;
    int wheelRemainderX_ = 0;
    int wheelRemainderY_ = 0;
    int clickButton_ = -1;
    int clickCount_ = 0;
    double clickTime_ = 0;
    CGPoint clickPosition_{};
};

Injector &injector() {
    static Injector instance;
    return instance;
}

}  // namespace

int permission(bool request) {
    if (!request) return AXIsProcessTrusted() ? 1 : 0;
    NSDictionary *options = @{(__bridge NSString *)kAXTrustedCheckOptionPrompt : @YES};
    return AXIsProcessTrustedWithOptions((__bridge CFDictionaryRef)options) ? 1 : 0;
}

int pointer(int x, int y, int buttons) { return injector().pointer(x, y, buttons); }

int setDisplay(int64_t displayId) { return injector().setDisplay(displayId); }

// 缺授权由 permission 报告；授权之后没有 Windows 那样悄悄丢弃的情况。
int obstacle() { return GORC_INPUT_OBSTACLE_NONE; }

int wheel(int deltaX, int deltaY) { return injector().wheel(deltaX, deltaY); }

int key(int usage, bool pressed, int modifiers) { return injector().key(usage, pressed, modifiers); }

int text(const char *utf8) {
    @autoreleasepool {
        return injector().text(utf8);
    }
}

int reset() { return injector().reset(); }

}  // namespace gorc::input
