// Linux 输入注入（engine.h 的 gorc_input_*，ADR-036）：
// - X11 会话用 XTest，不需要授权；
// - Wayland 会话经系统门户（portal_session.cpp），用户在共享屏幕的弹窗里一并允许。
//
// 按键：协议里的 HID 用法码表示物理键位，换成内核的 evdev 键码（X11 的键码再加 8），由被控端当前的键盘布局解释。
// 按住不放时由系统自己重复；主控端发来的重复按下不再注入，否则会重复两遍。
// 文本：键盘布局里有的字符按键输入；整段里有一个打不出来（中文、表情）就经剪贴板粘贴（paste_text.cpp）。
// 试过的其他办法都不可靠：门户能直接送字符，GNOME 却只认布局里有的，还会丢掉 Shift；X11 上把空闲键位临时改成要输入的字符，
// 开着输入法框架时与普通按键混在一起会串位，每改一次整个桌面还要重新读一遍键盘布局。
// 引擎记录按下的按钮与按键，会话结束（gorc_input_reset）时全部抬起。
#include "input/input_injector.hpp"

#include <X11/XKBlib.h>
#include <X11/Xutil.h>
#include <X11/extensions/XTest.h>
#include <X11/keysym.h>
#include <glib.h>
#include <linux/input-event-codes.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <bitset>
#include <cmath>
#include <deque>
#include <iterator>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "platform/linux/paste_text.hpp"
#include "platform/linux/portal_session.hpp"
#include "platform/linux/session_linux.hpp"
#include "platform/linux/x11_common.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::input {
namespace {

using linux_desktop::PortalSession;
using linux_desktop::PortalStream;

constexpr const char *kTag = "input";
constexpr int kButtonCount = 5;
constexpr int kWheelNotch = 120;
/** X11 键码 = evdev 键码 + 8。 */
constexpr int kX11Offset = 8;
constexpr int64_t kDisplayRecheckMillis = 1000;

/** USB HID 键盘页（0x07）用法码 → evdev 键码；没有对应键的为 0。 */
const std::array<uint16_t, 256> &hidToEvdev() {
    static const std::array<uint16_t, 256> table = [] {
        std::array<uint16_t, 256> map{};
        const uint16_t letters[] = {KEY_A, KEY_B, KEY_C, KEY_D, KEY_E, KEY_F, KEY_G, KEY_H, KEY_I, KEY_J, KEY_K, KEY_L, KEY_M,
                                    KEY_N, KEY_O, KEY_P, KEY_Q, KEY_R, KEY_S, KEY_T, KEY_U, KEY_V, KEY_W, KEY_X, KEY_Y, KEY_Z};
        for (size_t i = 0; i < std::size(letters); ++i) map[0x04 + i] = letters[i];
        for (uint16_t i = 0; i < 10; ++i) map[0x1E + i] = static_cast<uint16_t>(KEY_1 + i);  // 1–9、0
        const uint16_t fromEnter[] = {KEY_ENTER,     KEY_ESC,       KEY_BACKSPACE, KEY_TAB,        KEY_SPACE,      KEY_MINUS, KEY_EQUAL,
                                      KEY_LEFTBRACE, KEY_RIGHTBRACE, KEY_BACKSLASH, KEY_BACKSLASH, KEY_SEMICOLON,  KEY_APOSTROPHE,
                                      KEY_GRAVE,     KEY_COMMA,     KEY_DOT,       KEY_SLASH,      KEY_CAPSLOCK};
        for (size_t i = 0; i < std::size(fromEnter); ++i) map[0x28 + i] = fromEnter[i];
        for (uint16_t i = 0; i < 10; ++i) map[0x3A + i] = static_cast<uint16_t>(KEY_F1 + i);  // F1–F10
        map[0x44] = KEY_F11;
        map[0x45] = KEY_F12;
        const uint16_t fromPrint[] = {KEY_SYSRQ, KEY_SCROLLLOCK, KEY_PAUSE, KEY_INSERT, KEY_HOME, KEY_PAGEUP, KEY_DELETE,
                                      KEY_END,   KEY_PAGEDOWN,   KEY_RIGHT, KEY_LEFT,   KEY_DOWN, KEY_UP,     KEY_NUMLOCK,
                                      KEY_KPSLASH, KEY_KPASTERISK, KEY_KPMINUS, KEY_KPPLUS, KEY_KPENTER, KEY_KP1, KEY_KP2,
                                      KEY_KP3,   KEY_KP4,        KEY_KP5,   KEY_KP6,    KEY_KP7,  KEY_KP8,    KEY_KP9,
                                      KEY_KP0,   KEY_KPDOT,      KEY_102ND, KEY_COMPOSE};
        for (size_t i = 0; i < std::size(fromPrint); ++i) map[0x46 + i] = fromPrint[i];
        map[0x67] = KEY_KPEQUAL;
        for (uint16_t i = 0; i < 12; ++i) map[0x68 + i] = static_cast<uint16_t>(KEY_F13 + i);  // F13–F24
        map[0x7F] = KEY_MUTE;
        map[0x80] = KEY_VOLUMEUP;
        map[0x81] = KEY_VOLUMEDOWN;
        map[0x87] = KEY_RO;
        map[0x88] = KEY_KATAKANAHIRAGANA;
        map[0x89] = KEY_YEN;
        map[0x8A] = KEY_HENKAN;
        map[0x8B] = KEY_MUHENKAN;
        map[0x90] = KEY_HANGEUL;
        map[0x91] = KEY_HANJA;
        const uint16_t modifiers[] = {KEY_LEFTCTRL,  KEY_LEFTSHIFT,  KEY_LEFTALT,  KEY_LEFTMETA,
                                      KEY_RIGHTCTRL, KEY_RIGHTSHIFT, KEY_RIGHTALT, KEY_RIGHTMETA};
        for (size_t i = 0; i < std::size(modifiers); ++i) map[0xE0 + i] = modifiers[i];
        return map;
    }();
    return table;
}

/** Unicode 字符 → X11 keysym：Latin-1 相同，其余加 0x01000000；换行、制表符对应按键。 */
uint32_t keysymOf(gunichar character) {
    if (character == '\n' || character == '\r') return XK_Return;
    if (character == '\t') return XK_Tab;
    if ((character >= 0x20 && character <= 0x7E) || (character >= 0xA0 && character <= 0xFF)) return character;
    return character < 0x20 || character == 0x7F ? 0 : 0x01000000u | character;
}

/** 打出一个字符要按的键。 */
struct Stroke {
    int code = 0;  // evdev
    bool shift = false;
};

/**
 * 当前的键盘布局。Wayland 会话里从 XWayland 读：桌面会把自己的布局同步给它，但装了几个布局时不知道现在用的是哪个，
 * 按第一个找；第一个打不出来（俄文等）就改用粘贴。
 */
class KeyLayout {
public:
    /** 每个字符都能用一个键（最多加 Shift）打出来时返回 true。每次都重新查，用户可能刚换过布局。 */
    bool strokes(const std::vector<uint32_t> &keysyms, bool tracked, std::vector<Stroke> &out) {
        if (!display_) display_ = x11::connect();
        if (!display_) return false;
        Display *display = display_.get();
        while (XPending(display) > 0) {
            XEvent event;
            XNextEvent(display, &event);
            if (event.type == MappingNotify) XRefreshKeyboardMapping(&event.xmapping);
        }
        XkbStateRec state{};
        if (tracked) XkbGetState(display, XkbUseCoreKbd, &state);
        for (const uint32_t keysym : keysyms) {
            Stroke stroke;
            if (!find(keysym, state.group, stroke)) return false;
            const bool letter = (keysym >= XK_a && keysym <= XK_z) || (keysym >= XK_A && keysym <= XK_Z);
            if (letter && (state.locked_mods & LockMask) != 0) stroke.shift = !stroke.shift;
            out.push_back(stroke);
        }
        return true;
    }

private:
    bool find(uint32_t keysym, int group, Stroke &out) {
        int minimum = 0;
        int maximum = 0;
        XDisplayKeycodes(display_.get(), &minimum, &maximum);
        for (int level = 0; level < 2; ++level) {
            for (int code = minimum; code <= maximum; ++code) {
                if (XkbKeycodeToKeysym(display_.get(), static_cast<KeyCode>(code), group, level) != keysym) continue;
                out = {code - kX11Offset, level == 1};
                return true;
            }
        }
        return false;
    }

    x11::Connection display_;
};

/** 两种会话各自的发送方式；调用都已串行。 */
class Backend {
public:
    virtual ~Backend() = default;
    virtual int permission(bool request) = 0;
    virtual void move(int64_t display, int x, int y) = 0;
    /** index 为协议的位序：左、右、中、后退、前进。 */
    virtual void button(int index, bool pressed) = 0;
    /** 协议的约定：120 为一格，Y 正值向上，X 正值向右。 */
    virtual void wheel(int deltaX, int deltaY) = 0;
    virtual void key(int evdev, bool pressed) = 0;
    /** 同一段文字的两种形式：keysyms 逐字符，utf8 为原文。 */
    virtual void text(const std::vector<uint32_t> &keysyms, const std::string &utf8) {
        std::vector<Stroke> strokes;
        const bool typeable = layout_.strokes(keysyms, tracksLayout(), strokes);
        if (!typeable) {
            const bool pasted = linux_desktop::pasteText(utf8, [this] {
                key(KEY_LEFTSHIFT, true);
                key(KEY_INSERT, true);
                key(KEY_INSERT, false);
                key(KEY_LEFTSHIFT, false);
            }, !tracksLayout());
            if (!pasted) log::warn(kTag, "连不上 X 服务器，无法输入键盘上没有的文字");
            return;
        }
        for (const Stroke &stroke : strokes) {
            if (stroke.shift) key(KEY_LEFTSHIFT, true);
            key(stroke.code, true);
            key(stroke.code, false);
            if (stroke.shift) key(KEY_LEFTSHIFT, false);
        }
    }
    virtual void finish() {}
    virtual bool hasDisplay(int64_t display) = 0;

protected:
    /** X 服务器报告的当前布局与大小写锁定是不是准的：XWayland 只在自己的窗口有焦点时才知道。 */
    virtual bool tracksLayout() const = 0;

private:
    KeyLayout layout_;
};

// ---- X11 -----------------------------------------------------------------------------------------

class X11Backend final : public Backend {
public:
    int permission(bool) override {
        if (!ensure()) return GORC_ERR_NOT_SUPPORTED;
        int unused = 0;
        return XTestQueryExtension(display_.get(), &unused, &unused, &unused, &unused) ? 1 : GORC_ERR_NOT_SUPPORTED;
    }

    void move(int64_t display, int x, int y) override {
        if (!ensure()) return;
        const int64_t now = clock::nowMicros() / 1000;
        if (display != monitorId_ || now - checkedAt_ > kDisplayRecheckMillis) {
            // 被拔掉时退回主显示器。
            if (!x11::findMonitor(display_.get(), display, monitor_)) x11::findMonitor(display_.get(), 0, monitor_);
            monitorId_ = display;
            checkedAt_ = now;
        }
        const auto pixel = [](int value, int extent) {
            return static_cast<int>(std::lround(static_cast<double>(value) * (extent - 1) / kCoordinateMax));
        };
        XTestFakeMotionEvent(display_.get(), -1, monitor_.x + pixel(x, monitor_.width), monitor_.y + pixel(y, monitor_.height), CurrentTime);
        XFlush(display_.get());
    }

    void button(int index, bool pressed) override {
        if (!ensure()) return;
        static constexpr unsigned kButtons[] = {1, 3, 2, 8, 9};
        XTestFakeButtonEvent(display_.get(), kButtons[index], pressed ? True : False, CurrentTime);
        XFlush(display_.get());
    }

    // 核心协议里滚轮就是第 4–7 号按钮，一格一下；触控板送来的零头攒够一格再发。
    void wheel(int deltaX, int deltaY) override {
        if (!ensure()) return;
        scroll(remainderY_, deltaY, 4, 5);
        scroll(remainderX_, deltaX, 7, 6);
        XFlush(display_.get());
    }

    void key(int evdev, bool pressed) override {
        if (!ensure()) return;
        XTestFakeKeyEvent(display_.get(), static_cast<unsigned>(evdev + kX11Offset), pressed ? True : False, CurrentTime);
        XFlush(display_.get());
    }

    void finish() override {
        remainderX_ = 0;
        remainderY_ = 0;
    }

    bool hasDisplay(int64_t display) override {
        x11::Monitor unused;
        return ensure() && x11::findMonitor(display_.get(), display, unused);
    }

protected:
    bool tracksLayout() const override { return true; }

private:
    bool ensure() {
        if (!display_) display_ = x11::connect();
        return display_ != nullptr;
    }

    void scroll(int &remainder, int delta, unsigned positive, unsigned negative) {
        remainder += delta;
        while (std::abs(remainder) >= kWheelNotch) {
            const unsigned button = remainder > 0 ? positive : negative;
            XTestFakeButtonEvent(display_.get(), button, True, CurrentTime);
            XTestFakeButtonEvent(display_.get(), button, False, CurrentTime);
            remainder -= remainder > 0 ? kWheelNotch : -kWheelNotch;
        }
    }

    x11::Connection display_;
    x11::Monitor monitor_;
    int64_t monitorId_ = -1;
    int64_t checkedAt_ = 0;
    int remainderX_ = 0;
    int remainderY_ = 0;
};

// ---- Wayland -------------------------------------------------------------------------------------

class PortalBackend final : public Backend {
public:
    int permission(bool request) override {
        if (portal_.active()) return portal_.canControl() ? 1 : 0;
        if (request) portal_.request();
        return 0;
    }

    void move(int64_t display, int x, int y) override {
        const std::vector<PortalStream> streams = portal_.streams();
        if (streams.empty()) return;
        const PortalStream *target = &streams.front();
        for (const PortalStream &stream : streams) {
            if (stream.id == display) target = &stream;
        }
        portal_.pointer(target->node, static_cast<double>(x) * (target->inputWidth - 1) / kCoordinateMax,
                        static_cast<double>(y) * (target->inputHeight - 1) / kCoordinateMax);
    }

    void button(int index, bool pressed) override {
        static constexpr int kButtons[] = {BTN_LEFT, BTN_RIGHT, BTN_MIDDLE, BTN_SIDE, BTN_EXTRA};
        portal_.button(kButtons[index], pressed);
    }

    void wheel(int deltaX, int deltaY) override {
        // 门户的方向与 Wayland 相同：正值向下、向右。整格按格发，零头按平滑滚动发（一格约 10 个单位）。
        if (deltaX % kWheelNotch == 0 && deltaY % kWheelNotch == 0) {
            if (deltaY != 0) portal_.axisSteps(0, -deltaY / kWheelNotch);
            if (deltaX != 0) portal_.axisSteps(1, deltaX / kWheelNotch);
        } else {
            portal_.axis(deltaX * 10.0 / kWheelNotch, -deltaY * 10.0 / kWheelNotch);
        }
    }

    void key(int evdev, bool pressed) override { portal_.keycode(evdev, pressed); }

    bool hasDisplay(int64_t display) override {
        if (display == 0) return true;
        const std::vector<PortalStream> streams = portal_.streams();
        return std::any_of(streams.begin(), streams.end(), [&](const PortalStream &stream) { return stream.id == display; });
    }

protected:
    bool tracksLayout() const override { return false; }

private:
    PortalSession &portal_ = PortalSession::instance();
};

// ---- 公共部分 ------------------------------------------------------------------------------------

class Injector {
public:
    Injector() {
        if (linux_desktop::isWayland()) backend_ = std::make_unique<PortalBackend>();
        else backend_ = std::make_unique<X11Backend>();
    }

    int permission(bool request) {
        std::lock_guard<std::mutex> lock(mutex_);
        return backend_->permission(request);
    }

    int pointer(int x, int y, int buttons) {
        std::lock_guard<std::mutex> lock(mutex_);
        // 先移动（按住按钮时就是拖动），再在新位置上逐个处理按下、抬起。
        if (!hasPosition_ || x != x_ || y != y_) {
            backend_->move(display_, x, y);
            x_ = x;
            y_ = y;
            hasPosition_ = true;
        }
        const int changed = buttons ^ buttons_;
        for (int index = 0; index < kButtonCount; ++index) {
            if ((changed & (1 << index)) != 0) backend_->button(index, (buttons & (1 << index)) != 0);
        }
        buttons_ = buttons;
        return GORC_OK;
    }

    int wheel(int deltaX, int deltaY) {
        std::lock_guard<std::mutex> lock(mutex_);
        backend_->wheel(deltaX, deltaY);
        return GORC_OK;
    }

    int key(int usage, bool pressed) {
        const int code = usage < 256 ? hidToEvdev()[static_cast<size_t>(usage)] : 0;
        if (code == 0) return GORC_ERR_NOT_FOUND;
        std::lock_guard<std::mutex> lock(mutex_);
        if (keysDown_.test(static_cast<size_t>(usage)) == pressed) return GORC_OK;  // 重复的按下由系统自己产生
        keysDown_.set(static_cast<size_t>(usage), pressed);
        backend_->key(code, pressed);
        return GORC_OK;
    }

    int text(const char *utf8) {
        if (g_utf8_validate(utf8, -1, nullptr) == FALSE) return GORC_ERR_INVALID_ARGUMENT;
        std::vector<uint32_t> keysyms;
        for (const char *at = utf8; *at != '\0'; at = g_utf8_next_char(at)) {
            const uint32_t symbol = keysymOf(g_utf8_get_char(at));
            if (symbol != 0) keysyms.push_back(symbol);
        }
        std::lock_guard<std::mutex> lock(mutex_);
        if (!keysyms.empty()) backend_->text(keysyms, utf8);
        return GORC_OK;
    }

    int reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        for (int index = 0; index < kButtonCount; ++index) {
            if ((buttons_ & (1 << index)) != 0) backend_->button(index, false);
        }
        buttons_ = 0;
        for (size_t usage = 0; usage < keysDown_.size(); ++usage) {
            if (keysDown_.test(usage)) backend_->key(hidToEvdev()[usage], false);
        }
        keysDown_.reset();
        backend_->finish();
        return GORC_OK;
    }

    int setDisplay(int64_t display) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (display != 0 && !backend_->hasDisplay(display)) return GORC_ERR_NOT_FOUND;
        display_ = display;
        // 同一组归一化坐标在另一块显示器上是另一个位置：下一次指针事件一定要移动。
        hasPosition_ = false;
        return GORC_OK;
    }

private:
    std::mutex mutex_;
    std::unique_ptr<Backend> backend_;
    int64_t display_ = 0;
    int x_ = 0;
    int y_ = 0;
    bool hasPosition_ = false;
    int buttons_ = 0;
    std::bitset<256> keysDown_;
};

Injector &injector() {
    static auto *instance = new Injector();  // 不析构：进程退出时数据通道的回调可能还在路上
    return *instance;
}

}  // namespace

int permission(bool request) { return injector().permission(request); }
int pointer(int x, int y, int buttons) { return injector().pointer(x, y, buttons); }
int wheel(int deltaX, int deltaY) { return injector().wheel(deltaX, deltaY); }
// 修饰键状态由各个修饰键自己的按下、抬起体现。
int key(int usage, bool pressed, int) { return injector().key(usage, pressed); }
int text(const char *utf8) { return injector().text(utf8); }
int reset() { return injector().reset(); }
int setDisplay(int64_t displayId) { return injector().setDisplay(displayId); }
int obstacle() { return GORC_INPUT_OBSTACLE_NONE; }

}  // namespace gorc::input
