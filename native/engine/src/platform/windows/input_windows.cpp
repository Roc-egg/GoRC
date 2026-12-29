// Windows 输入注入（engine.h 的 gorc_input_*，ADR-023 P4）：SendInput 把键鼠事件插进系统输入流，应用看到的与本机键鼠相同。
//
// - 坐标：默认映射到主显示器（MOUSEEVENTF_ABSOLUTE 的 0–65535 正好对应它，与 DPI 缩放无关）；
//   gorc_input_set_display 指定别的显示器后，先换算成该显示器上的像素，再用 MOUSEEVENTF_VIRTUALDESK 映射到虚拟桌面，
//   与 DXGI 采集的显示器一致（video_source_windows.cpp）。显示器区域每秒复查一次，被拔掉时退回主显示器。
// - 按键用扫描码（KEYEVENTF_SCANCODE）：协议里的 HID 用法码表示物理键位，扫描码同样是物理键位，由被控端当前的
//   键盘布局解释；少数没有稳定扫描码的键（Pause、PrintScreen、NumLock、音量）改用虚拟键码。
// - 不需要系统授权。但按 UIPI，普通权限的进程向管理员权限的窗口注入会被系统静默丢弃，UAC 安全桌面也收不到；
//   这些场景要靠 V1.x 的 SYSTEM 服务（docs/02 §3.5）。提权的窗口在前台时，连移动光标也不行，重连也没用；obstacle()
//   把它查出来，主控端才说得清为什么没反应。
// - 引擎记录按下的按钮与按键，会话结束（gorc_input_reset）时全部抬起，被控端不会留下“粘住”的键。
#include "input/input_injector.hpp"
#include "platform/windows/display_windows.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <array>
#include <bitset>
#include <cstdint>
#include <iterator>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "util/log.hpp"

namespace gorc::input {
namespace {

constexpr const char *kTag = "input";
constexpr int kButtonCount = 5;
/** 键码表的标志位：低 8 位是扫描码或虚拟键码。 */
constexpr uint16_t kExtended = 0x100;    // E0 前缀的扩展键
constexpr uint16_t kVirtualKey = 0x200;  // 低 8 位是虚拟键码
constexpr uint16_t kNoKey = 0;

/** USB HID 键盘页（0x07）用法码 → Set 1 扫描码（或虚拟键码）；没有对应键的为 kNoKey。 */
const std::array<uint16_t, 256> &hidToKeyCode() {
    static const std::array<uint16_t, 256> table = [] {
        std::array<uint16_t, 256> map{};
        const uint16_t letters[] = {0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
                                    0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C};
        for (size_t i = 0; i < std::size(letters); ++i) map[0x04 + i] = letters[i];
        for (uint16_t i = 0; i < 10; ++i) map[0x1E + i] = static_cast<uint16_t>(0x02 + i);  // 1–9、0
        map[0x28] = 0x1C;                // Enter
        map[0x29] = 0x01;                // Esc
        map[0x2A] = 0x0E;                // Backspace
        map[0x2B] = 0x0F;                // Tab
        map[0x2C] = 0x39;                // 空格
        map[0x2D] = 0x0C;                // -
        map[0x2E] = 0x0D;                // =
        map[0x2F] = 0x1A;                // [
        map[0x30] = 0x1B;                // ]
        map[0x31] = 0x2B;                // 反斜杠
        map[0x32] = 0x2B;                // 非美式键盘的 #~，与反斜杠同一扫描码
        map[0x33] = 0x27;                // ;
        map[0x34] = 0x28;                // '
        map[0x35] = 0x29;                // `
        map[0x36] = 0x33;                // ,
        map[0x37] = 0x34;                // .
        map[0x38] = 0x35;                // /
        map[0x39] = 0x3A;                // CapsLock
        for (uint16_t i = 0; i < 10; ++i) map[0x3A + i] = static_cast<uint16_t>(0x3B + i);  // F1–F10
        map[0x44] = 0x57;                                // F11
        map[0x45] = 0x58;                                // F12
        map[0x46] = kVirtualKey | kExtended | VK_SNAPSHOT;  // PrintScreen
        map[0x47] = 0x46;                                // ScrollLock
        map[0x48] = kVirtualKey | VK_PAUSE;              // Pause（扫描码是 E1 前缀的特殊序列）
        map[0x49] = kExtended | 0x52;                    // Insert
        map[0x4A] = kExtended | 0x47;                    // Home
        map[0x4B] = kExtended | 0x49;                    // PageUp
        map[0x4C] = kExtended | 0x53;                    // Delete
        map[0x4D] = kExtended | 0x4F;                    // End
        map[0x4E] = kExtended | 0x51;                    // PageDown
        map[0x4F] = kExtended | 0x4D;                    // →
        map[0x50] = kExtended | 0x4B;                    // ←
        map[0x51] = kExtended | 0x50;                    // ↓
        map[0x52] = kExtended | 0x48;                    // ↑
        map[0x53] = kVirtualKey | kExtended | VK_NUMLOCK;  // NumLock（与 Pause 共用扫描码 0x45）
        map[0x54] = kExtended | 0x35;                    // 小键盘 /
        map[0x55] = 0x37;                                // 小键盘 *
        map[0x56] = 0x4A;                                // 小键盘 -
        map[0x57] = 0x4E;                                // 小键盘 +
        map[0x58] = kExtended | 0x1C;                    // 小键盘 Enter
        const uint16_t keypad[] = {0x4F, 0x50, 0x51, 0x4B, 0x4C, 0x4D, 0x47, 0x48, 0x49};  // 小键盘 1–9
        for (size_t i = 0; i < std::size(keypad); ++i) map[0x59 + i] = keypad[i];
        map[0x62] = 0x52;                                // 小键盘 0
        map[0x63] = 0x53;                                // 小键盘 .
        map[0x64] = 0x56;                                // 非美式键盘的 \|
        map[0x65] = kExtended | 0x5D;                    // 菜单键（Application）
        map[0x67] = 0x59;                                // 小键盘 =
        const uint16_t highFunctionKeys[] = {0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x76};
        for (size_t i = 0; i < std::size(highFunctionKeys); ++i) map[0x68 + i] = highFunctionKeys[i];  // F13–F24
        map[0x7F] = kVirtualKey | kExtended | VK_VOLUME_MUTE;
        map[0x80] = kVirtualKey | kExtended | VK_VOLUME_UP;
        map[0x81] = kVirtualKey | kExtended | VK_VOLUME_DOWN;
        map[0x87] = 0x73;  // International1（日文 ろ）
        map[0x88] = 0x70;  // International2（片假名/平假名）
        map[0x89] = 0x7D;  // International3（日文 ¥）
        map[0x8A] = 0x79;  // International4（変換）
        map[0x8B] = 0x7B;  // International5（無変換）
        map[0x90] = 0x72;  // LANG1（韩文 한/영、日文かな）
        map[0x91] = 0x71;  // LANG2（韩文 한자、日文英数）
        map[0xE0] = 0x1D;                // 左 Ctrl
        map[0xE1] = 0x2A;                // 左 Shift
        map[0xE2] = 0x38;                // 左 Alt
        map[0xE3] = kExtended | 0x5B;    // 左 Win（主控端的 Cmd 也映射到这里）
        map[0xE4] = kExtended | 0x1D;    // 右 Ctrl
        map[0xE5] = 0x36;                // 右 Shift
        map[0xE6] = kExtended | 0x38;    // 右 Alt（AltGr）
        map[0xE7] = kExtended | 0x5C;    // 右 Win
        return map;
    }();
    return table;
}

INPUT keyInput(uint16_t code, bool pressed) {
    INPUT input{};
    input.type = INPUT_KEYBOARD;
    if ((code & kVirtualKey) != 0) {
        const auto virtualKey = static_cast<WORD>(code & 0xFF);
        input.ki.wVk = virtualKey;
        input.ki.wScan = static_cast<WORD>(MapVirtualKeyW(virtualKey, MAPVK_VK_TO_VSC));
    } else {
        input.ki.wScan = static_cast<WORD>(code & 0xFF);
        input.ki.dwFlags = KEYEVENTF_SCANCODE;
    }
    if ((code & kExtended) != 0) input.ki.dwFlags |= KEYEVENTF_EXTENDEDKEY;
    if (!pressed) input.ki.dwFlags |= KEYEVENTF_KEYUP;
    return input;
}

/** 协议按钮位序（左、右、中、后退、前进）→ SendInput 的按下/抬起标志与附加数据。 */
INPUT buttonInput(int index, bool pressed) {
    INPUT input{};
    input.type = INPUT_MOUSE;
    switch (index) {
        case 0:
            input.mi.dwFlags = pressed ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
            break;
        case 1:
            input.mi.dwFlags = pressed ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;
            break;
        case 2:
            input.mi.dwFlags = pressed ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
            break;
        default:
            input.mi.dwFlags = pressed ? MOUSEEVENTF_XDOWN : MOUSEEVENTF_XUP;
            input.mi.mouseData = index == 3 ? XBUTTON1 : XBUTTON2;
            break;
    }
    return input;
}

/** 进程的完整性级别（SECURITY_MANDATORY_*_RID）；查不到时为空，原因在 GetLastError。 */
std::optional<DWORD> integrityLevel(HANDLE process) {
    HANDLE token = nullptr;
    if (!OpenProcessToken(process, TOKEN_QUERY, &token)) return std::nullopt;
    alignas(TOKEN_MANDATORY_LABEL) BYTE buffer[sizeof(TOKEN_MANDATORY_LABEL) + SECURITY_MAX_SID_SIZE];
    DWORD length = 0;
    std::optional<DWORD> level;
    if (GetTokenInformation(token, TokenIntegrityLevel, buffer, sizeof(buffer), &length)) {
        PSID sid = reinterpret_cast<TOKEN_MANDATORY_LABEL *>(buffer)->Label.Sid;
        level = *GetSidSubAuthority(sid, static_cast<DWORD>(*GetSidSubAuthorityCount(sid) - 1));
    }
    CloseHandle(token);
    return level;
}

/** 前台窗口属于权限更高的进程：系统不让本进程的注入生效，光标也移不动。 */
bool foregroundIsElevated() {
    static const std::optional<DWORD> own = integrityLevel(GetCurrentProcess());
    HWND window = GetForegroundWindow();
    DWORD processId = 0;
    if (!own.has_value() || window == nullptr) return false;
    GetWindowThreadProcessId(window, &processId);
    if (processId == 0 || processId == GetCurrentProcessId()) return false;
    // 普通权限查不到提权进程的令牌，“拒绝访问”本身就说明对方权限更高；本进程已经提权时不这样推断。
    const bool deniedMeansElevated = *own < SECURITY_MANDATORY_HIGH_RID;
    HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, processId);
    if (process == nullptr) return deniedMeansElevated && GetLastError() == ERROR_ACCESS_DENIED;
    const std::optional<DWORD> level = integrityLevel(process);
    const DWORD error = level.has_value() ? ERROR_SUCCESS : GetLastError();
    CloseHandle(process);
    return level.has_value() ? *level > *own : deniedMeansElevated && error == ERROR_ACCESS_DENIED;
}

/** 正显示着锁屏或 UAC 确认：普通权限的进程打不开那个桌面。 */
bool onSecureDesktop() {
    HDESK desktop = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS);
    if (desktop == nullptr) return true;
    CloseDesktop(desktop);
    return false;
}

/** 有程序（多为游戏）把光标限制在一小块里，这时光标不动是正常的。 */
bool cursorIsClipped() {
    RECT clip{};
    if (!GetClipCursor(&clip)) return false;
    return clip.right - clip.left < GetSystemMetrics(SM_CXVIRTUALSCREEN) ||
           clip.bottom - clip.top < GetSystemMetrics(SM_CYVIRTUALSCREEN);
}

class Injector {
public:
    int pointer(int x, int y, int buttons) {
        std::lock_guard<std::mutex> lock(mutex_);
        std::vector<INPUT> inputs;
        if (!hasPosition_ || x != x_ || y != y_) watchCursor();
        // 先移动（按住按钮时系统自然视为拖动），再在新位置上逐个处理按下、抬起。
        if (!hasPosition_ || x != x_ || y != y_) {
            INPUT move{};
            move.type = INPUT_MOUSE;
            move.mi.dx = x;
            move.mi.dy = y;
            move.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE;
            if (display_ != 0 && mapToDisplay(x, y, move.mi.dx, move.mi.dy)) move.mi.dwFlags |= MOUSEEVENTF_VIRTUALDESK;
            inputs.push_back(move);
            x_ = x;
            y_ = y;
            hasPosition_ = true;
        }
        const int changed = buttons ^ buttons_;
        for (int index = 0; index < kButtonCount; ++index) {
            const int bit = 1 << index;
            if ((changed & bit) == 0) continue;
            inputs.push_back(buttonInput(index, (buttons & bit) != 0));
        }
        buttons_ = buttons;
        return send(inputs);
    }

    int wheel(int deltaX, int deltaY) {
        std::lock_guard<std::mutex> lock(mutex_);
        // 协议与 Windows 的约定相同：一格 120，Y 正值向上（远离用户），X 正值向右。
        std::vector<INPUT> inputs;
        if (deltaY != 0) {
            INPUT input{};
            input.type = INPUT_MOUSE;
            input.mi.dwFlags = MOUSEEVENTF_WHEEL;
            input.mi.mouseData = static_cast<DWORD>(deltaY);
            inputs.push_back(input);
        }
        if (deltaX != 0) {
            INPUT input{};
            input.type = INPUT_MOUSE;
            input.mi.dwFlags = MOUSEEVENTF_HWHEEL;
            input.mi.mouseData = static_cast<DWORD>(deltaX);
            inputs.push_back(input);
        }
        return send(inputs);
    }

    int key(int usage, bool pressed) {
        const uint16_t code = usage < 256 ? hidToKeyCode()[static_cast<size_t>(usage)] : kNoKey;
        if (code == kNoKey) return GORC_ERR_NOT_FOUND;
        std::lock_guard<std::mutex> lock(mutex_);
        // 按住不放时主控端会重复发送按下，Windows 的自动重复本来就是连续的按下事件，原样注入即可。
        keysDown_.set(static_cast<size_t>(usage), pressed);
        return send({keyInput(code, pressed)});
    }

    int text(const char *utf8) {
        const int length = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, nullptr, 0);
        if (length <= 0) return GORC_ERR_INVALID_ARGUMENT;
        std::wstring wide(static_cast<size_t>(length), L'\0');
        MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, wide.data(), length);
        wide.pop_back();  // 结尾的 \0
        std::lock_guard<std::mutex> lock(mutex_);
        // KEYEVENTF_UNICODE 逐个 UTF-16 单元注入（代理对的两半依次送出，系统会拼回一个字符），不受当前键盘布局与修饰键影响。
        std::vector<INPUT> inputs;
        inputs.reserve(wide.size() * 2);
        for (const wchar_t unit : wide) {
            for (const bool down : {true, false}) {
                INPUT input{};
                input.type = INPUT_KEYBOARD;
                input.ki.wScan = static_cast<WORD>(unit);
                input.ki.dwFlags = KEYEVENTF_UNICODE | (down ? 0 : KEYEVENTF_KEYUP);
                inputs.push_back(input);
            }
        }
        return send(inputs);
    }

    int reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        std::vector<INPUT> inputs;
        for (int index = 0; index < kButtonCount; ++index) {
            if ((buttons_ & (1 << index)) != 0) inputs.push_back(buttonInput(index, false));
        }
        buttons_ = 0;
        for (size_t usage = 0; usage < keysDown_.size(); ++usage) {
            if (!keysDown_.test(usage)) continue;
            const uint16_t code = hidToKeyCode()[usage];
            if (code != kNoKey) inputs.push_back(keyInput(code, false));
        }
        keysDown_.reset();
        stillMoves_ = 0;
        return send(inputs);
    }

    int obstacle() {
        const int reason = findObstacle();
        std::lock_guard<std::mutex> lock(mutex_);
        if (reason == obstacle_) return reason;
        obstacle_ = reason;
        switch (reason) {
            case GORC_INPUT_OBSTACLE_ELEVATED_WINDOW:
                log::warn(kTag, "前台窗口的权限比 GoRC 高（以管理员身份运行），系统会丢弃注入的键鼠");
                break;
            case GORC_INPUT_OBSTACLE_SECURE_DESKTOP:
                log::warn(kTag, "正在锁屏或显示系统确认，注入的键鼠不起作用");
                break;
            case GORC_INPUT_OBSTACLE_UNRESPONSIVE:
                log::warn(kTag, "注入了移动，光标却没有动，原因不明（可能被安全软件拦下）");
                break;
            default:
                log::info(kTag, "注入的键鼠恢复正常");
                break;
        }
        return reason;
    }

private:
    int findObstacle() {
        if (onSecureDesktop()) return GORC_INPUT_OBSTACLE_SECURE_DESKTOP;
        if (foregroundIsElevated()) return GORC_INPUT_OBSTACLE_ELEVATED_WINDOW;
        bool still = false;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            still = stillMoves_ >= kStillMovesLimit;
        }
        return still && !cursorIsClipped() ? GORC_INPUT_OBSTACLE_UNRESPONSIVE : GORC_INPUT_OBSTACLE_NONE;
    }

    /** 调用方持有 [mutex_]。每次注入移动之前看一眼光标：之前的移动都没有让它挪动，就是没起作用。 */
    void watchCursor() {
        POINT at{};
        if (!GetCursorPos(&at)) return;
        stillMoves_ = at.x == cursor_.x && at.y == cursor_.y ? stillMoves_ + 1 : 0;
        cursor_ = at;
    }

    int send(const std::vector<INPUT> &inputs) {
        if (inputs.empty()) return GORC_OK;
        const UINT count = static_cast<UINT>(inputs.size());
        const UINT sent = SendInput(count, const_cast<INPUT *>(inputs.data()), static_cast<int>(sizeof(INPUT)));
        if (sent == count) return GORC_OK;
        // 常见原因：被控端正处在 UAC 安全桌面或锁屏界面。只记一次，避免每次移动都刷日志。
        if (!loggedFailure_) {
            loggedFailure_ = true;
            log::warn(kTag, "系统拒绝注入输入（错误 " + std::to_string(GetLastError()) + "），后续同类错误不再记录");
        }
        return GORC_ERR_PERMISSION_DENIED;
    }

public:
    /** 0 为主显示器；显示器不存在时返回 NOT_FOUND，映射不变。 */
    int setDisplay(int64_t displayId) {
        std::lock_guard<std::mutex> lock(mutex_);
        RECT rect{};
        if (displayId != 0 && !gorc::win::findMonitor(displayId, rect)) return GORC_ERR_NOT_FOUND;
        display_ = displayId;
        displayRect_ = rect;
        displayCheckedAt_ = GetTickCount64();
        displayFound_ = displayId != 0;
        // 同一组归一化坐标在另一块显示器上是另一个位置：下一次指针事件一定要移动。
        hasPosition_ = false;
        return GORC_OK;
    }

private:
    /**
     * 调用方持有 [mutex_]。归一化坐标 → 目标显示器上的像素 → 虚拟桌面上的 0–65535。
     * 显示器已不在（区域每秒复查一次）时返回 false，调用方按主显示器注入。
     */
    bool mapToDisplay(int x, int y, LONG &dx, LONG &dy) {
        const ULONGLONG now = GetTickCount64();
        if (now - displayCheckedAt_ >= kDisplayRecheckMillis) {
            displayFound_ = gorc::win::findMonitor(display_, displayRect_);
            displayCheckedAt_ = now;
        }
        if (!displayFound_) return false;
        const int width = displayRect_.right - displayRect_.left;
        const int height = displayRect_.bottom - displayRect_.top;
        const int virtualLeft = GetSystemMetrics(SM_XVIRTUALSCREEN);
        const int virtualTop = GetSystemMetrics(SM_YVIRTUALSCREEN);
        const int virtualWidth = GetSystemMetrics(SM_CXVIRTUALSCREEN);
        const int virtualHeight = GetSystemMetrics(SM_CYVIRTUALSCREEN);
        if (width <= 0 || height <= 0 || virtualWidth <= 1 || virtualHeight <= 1) return false;
        const int pixelX = displayRect_.left + MulDiv(x, width - 1, kCoordinateMax);
        const int pixelY = displayRect_.top + MulDiv(y, height - 1, kCoordinateMax);
        dx = MulDiv(pixelX - virtualLeft, kCoordinateMax, virtualWidth - 1);
        dy = MulDiv(pixelY - virtualTop, kCoordinateMax, virtualHeight - 1);
        return true;
    }

    static constexpr ULONGLONG kDisplayRecheckMillis = 1000;
    /** 画面放大时几次移动可能还不到一个像素，要连续这么多次不动才算。 */
    static constexpr int kStillMovesLimit = 40;

    std::mutex mutex_;
    int64_t display_ = 0;  // 坐标映射的显示器（\\.\DISPLAYn 的 n），0 为主显示器
    RECT displayRect_{};
    ULONGLONG displayCheckedAt_ = 0;
    bool displayFound_ = false;
    int x_ = 0;
    int y_ = 0;
    bool hasPosition_ = false;
    int buttons_ = 0;
    std::bitset<256> keysDown_;
    bool loggedFailure_ = false;
    POINT cursor_{-1, -1};
    int stillMoves_ = 0;
    int obstacle_ = GORC_INPUT_OBSTACLE_NONE;
};

Injector &injector() {
    static Injector instance;
    return instance;
}

}  // namespace

// Windows 注入不需要系统授权（UIPI 与安全桌面的限制见文件头）。
int permission(bool) { return 1; }

int pointer(int x, int y, int buttons) { return injector().pointer(x, y, buttons); }

int wheel(int deltaX, int deltaY) { return injector().wheel(deltaX, deltaY); }

// 修饰键状态由各个修饰键自己的按下/抬起事件体现，Windows 不需要像 macOS 那样把位图写进每个事件。
int key(int usage, bool pressed, int) { return injector().key(usage, pressed); }

int text(const char *utf8) { return injector().text(utf8); }

int reset() { return injector().reset(); }

int setDisplay(int64_t displayId) { return injector().setDisplay(displayId); }

int obstacle() { return injector().obstacle(); }

}  // namespace gorc::input
