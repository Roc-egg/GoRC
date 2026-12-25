// Linux 输入注入（engine.h 的 gorc_input_*，ADR-036）：
// - X11 会话用 XTest，不需要授权；
// - Wayland 会话经系统门户（portal_session.cpp），用户在共享屏幕的弹窗里一并允许。
//
// 按键：协议里的 HID 用法码表示物理键位，换成内核的 evdev 键码（X11 的键码再加 8），由被控端当前的键盘布局解释。
// 按住不放时由系统自己重复；主控端发来的重复按下不再注入，否则会重复两遍。
// 文本：X11 没有直接输入字符的办法，把没人用的键位临时映射成要输入的字符再按它；Wayland 上键盘布局里有的字符按键输入，
// 其余（中文、表情）经剪贴板粘贴（paste_text.cpp）——门户虽然能直接送字符，GNOME 却只认布局里有的，还会丢掉 Shift。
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
/** 改了键位映射后，等应用收到通知再按：太快的话应用还按旧映射解释。 */
constexpr useconds_t kRemapSettleMicros = 30'000;
/** 刚按过的键位过这么久才能改成别的字符：应用处理按键时读的是当时的映射，改早了前面的字会变成后面的。 */
constexpr int64_t kReuseMicros = 100'000;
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
    virtual void text(const std::vector<uint32_t> &keysyms, const std::string &utf8) = 0;
    virtual void finish() {}
    virtual bool hasDisplay(int64_t display) = 0;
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

    void text(const std::vector<uint32_t> &keysyms, const std::string &) override {
        if (!ensure()) return;
        if (spares_.empty()) findSpares();
        if (spares_.empty()) return;
        // 一批最多用掉全部空闲键位；同一个字符重复出现时共用一个。
        for (size_t start = 0; start < keysyms.size();) {
            std::vector<KeyCode> codes;
            bool remapped = false;
            size_t index = start;
            for (; index < keysyms.size(); ++index) {
                bool changed = false;
                const KeyCode code = assign(keysyms[index], codes, changed);
                if (code == 0) break;
                codes.push_back(code);
                remapped = remapped || changed;
            }
            if (remapped) {
                XSync(display_.get(), False);
                usleep(kRemapSettleMicros);
            }
            for (const KeyCode code : codes) {
                XTestFakeKeyEvent(display_.get(), code, True, CurrentTime);
                XTestFakeKeyEvent(display_.get(), code, False, CurrentTime);
            }
            XSync(display_.get(), False);
            const int64_t now = clock::nowMicros();
            for (Spare &spare : spares_) {
                if (std::find(codes.begin(), codes.end(), spare.code) != codes.end()) spare.usedAt = now;
            }
            if (index == start) break;
            start = index;
        }
    }

    void finish() override {
        // 还原借用的键位；刚输入的文字应用可能还没处理完，同样要等一等。
        if (!display_) return;
        int64_t latest = 0;
        for (const Spare &spare : spares_) latest = std::max(latest, spare.usedAt);
        const int64_t wait = latest == 0 ? 0 : latest + kReuseMicros - clock::nowMicros();
        if (wait > 0) usleep(static_cast<useconds_t>(wait));
        for (Spare &spare : spares_) {
            if (spare.keysym != 0) map(spare.code, NoSymbol);
            spare.keysym = 0;
        }
        remainderX_ = 0;
        remainderY_ = 0;
        XSync(display_.get(), False);
    }

    bool hasDisplay(int64_t display) override {
        x11::Monitor unused;
        return ensure() && x11::findMonitor(display_.get(), display, unused);
    }

private:
    struct Spare {
        KeyCode code = 0;
        uint32_t keysym = 0;
        int64_t usedAt = 0;
    };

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

    /** 没有映射任何字符的键位，从大到小取，最多 16 个。 */
    void findSpares() {
        int minimum = 0;
        int maximum = 0;
        XDisplayKeycodes(display_.get(), &minimum, &maximum);
        int perCode = 0;
        KeySym *symbols = XGetKeyboardMapping(display_.get(), static_cast<KeyCode>(minimum), maximum - minimum + 1, &perCode);
        if (symbols == nullptr) return;
        for (int code = maximum; code >= minimum && spares_.size() < 16; --code) {
            const KeySym *first = symbols + (code - minimum) * perCode;
            if (std::all_of(first, first + perCode, [](KeySym symbol) { return symbol == NoSymbol; })) {
                spares_.push_back({static_cast<KeyCode>(code), 0, 0});
            }
        }
        XFree(symbols);
        if (spares_.empty()) log::warn(kTag, "键盘布局没有空闲键位，无法直接输入文字");
    }

    void map(KeyCode code, KeySym symbol) {
        // 四个层级都映射成同一个字符：此刻按着的 Shift 等不影响结果。
        KeySym levels[] = {symbol, symbol, symbol, symbol};
        XChangeKeyboardMapping(display_.get(), code, 4, levels, 1);
    }

    /** 找到（或借用）输入 keysym 的键位；这一批里用过的不能再改，都用完时返回 0。 */
    KeyCode assign(uint32_t keysym, const std::vector<KeyCode> &used, bool &changed) {
        for (size_t i = 0; i < spares_.size(); ++i) {
            if (spares_[i].keysym != keysym) continue;
            const Spare spare = spares_[i];
            spares_.erase(spares_.begin() + static_cast<std::ptrdiff_t>(i));
            spares_.push_back(spare);  // 最近用过的放在最后
            return spare.code;
        }
        for (size_t i = 0; i < spares_.size(); ++i) {
            if (std::find(used.begin(), used.end(), spares_[i].code) != used.end()) continue;
            Spare spare = spares_[i];
            const int64_t wait = spare.usedAt == 0 ? 0 : spare.usedAt + kReuseMicros - clock::nowMicros();
            if (wait > 0) usleep(static_cast<useconds_t>(wait));
            spare.keysym = keysym;
            map(spare.code, keysym);
            changed = true;
            spares_.erase(spares_.begin() + static_cast<std::ptrdiff_t>(i));
            spares_.push_back(spare);
            return spare.code;
        }
        return 0;
    }

    x11::Connection display_;
    x11::Monitor monitor_;
    int64_t monitorId_ = -1;
    int64_t checkedAt_ = 0;
    int remainderX_ = 0;
    int remainderY_ = 0;
    std::vector<Spare> spares_;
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

    void text(const std::vector<uint32_t> &keysyms, const std::string &utf8) override {
        std::vector<Stroke> strokes;
        for (const uint32_t symbol : keysyms) {
            const std::optional<Stroke> stroke = strokeFor(symbol);
            if (!stroke) {
                const bool pasted = linux_desktop::pasteText(utf8, [this] {
                    portal_.keycode(KEY_LEFTSHIFT, true);
                    portal_.keycode(KEY_INSERT, true);
                    portal_.keycode(KEY_INSERT, false);
                    portal_.keycode(KEY_LEFTSHIFT, false);
                });
                if (!pasted) log::warn(kTag, "没有 XWayland，无法输入键盘上没有的文字");
                return;
            }
            strokes.push_back(*stroke);
        }
        for (const Stroke &stroke : strokes) {
            if (stroke.shift) portal_.keycode(KEY_LEFTSHIFT, true);
            portal_.keycode(stroke.code, true);
            portal_.keycode(stroke.code, false);
            if (stroke.shift) portal_.keycode(KEY_LEFTSHIFT, false);
        }
    }

    bool hasDisplay(int64_t display) override {
        if (display == 0) return true;
        const std::vector<PortalStream> streams = portal_.streams();
        return std::any_of(streams.begin(), streams.end(), [&](const PortalStream &stream) { return stream.id == display; });
    }

private:
    struct Stroke {
        int code = 0;
        bool shift = false;
    };

    /**
     * 当前键盘布局里打出这个字符的键，只用得到 Shift 的。布局从 XWayland 读：桌面会把自己的键盘布局同步给它，
     * 每次都重新读，用户可能刚换过。装了几个布局时按第一个找；第一个打不出来（俄文等）就改用粘贴。
     */
    std::optional<Stroke> strokeFor(uint32_t keysym) {
        if (!keymap_) keymap_ = x11::connect();
        if (!keymap_) return std::nullopt;
        Display *display = keymap_.get();
        while (XPending(display) > 0) {
            XEvent event;
            XNextEvent(display, &event);
            if (event.type == MappingNotify) XRefreshKeyboardMapping(&event.xmapping);
        }
        int minimum = 0;
        int maximum = 0;
        XDisplayKeycodes(display, &minimum, &maximum);
        for (int level = 0; level < 2; ++level) {
            for (int code = minimum; code <= maximum; ++code) {
                if (XkbKeycodeToKeysym(display, static_cast<KeyCode>(code), 0, level) == keysym) return Stroke{code - kX11Offset, level == 1};
            }
        }
        return std::nullopt;
    }

    PortalSession &portal_ = PortalSession::instance();
    x11::Connection keymap_;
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

}  // namespace gorc::input
