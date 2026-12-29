// 不用 AWT 的 GraphicsDevice.setFullScreenWindow（Compose 的 WindowPlacement.Fullscreen 就是它）：那是给游戏用的独占全屏，
// 标题栏还在、要独占显卡，窗口一失去焦点就最小化。远程画面是另一个原生窗口里的交换链，屏幕又常被远程软件采集着，独占会被打断，
// 窗口退回原来的大小，里面的内容却还按整个屏幕排版。
//
// 这里和浏览器的全屏一样，只是一个没有边框、与显示器一样大的普通窗口。AWT 每次都从实际的窗口与客户区算边框宽度，不用另外告诉它。
#include "platform/windows/borderless_window.hpp"

#include <map>

namespace gorc::platform::windows {
namespace {

struct Before {
    LONG_PTR style;
    LONG_PTR exStyle;
    RECT bounds;
    WINDOWPLACEMENT placement;
};

std::map<HWND, Before> &fullscreenWindows() {
    static std::map<HWND, Before> windows;
    return windows;
}

bool place(HWND window, const RECT &bounds) {
    // SWP_FRAMECHANGED：改了边框样式，要重新计算客户区。
    return SetWindowPos(window, nullptr, bounds.left, bounds.top, bounds.right - bounds.left, bounds.bottom - bounds.top,
                        SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED) != FALSE;
}

bool enter(HWND window) {
    if (fullscreenWindows().count(window) != 0) return true;
    MONITORINFO monitor{};
    monitor.cbSize = sizeof(monitor);
    if (!GetMonitorInfoW(MonitorFromWindow(window, MONITOR_DEFAULTTONEAREST), &monitor)) return false;
    Before before{};
    before.style = GetWindowLongPtrW(window, GWL_STYLE);
    before.exStyle = GetWindowLongPtrW(window, GWL_EXSTYLE);
    before.placement.length = sizeof(before.placement);
    if (!GetWindowRect(window, &before.bounds) || !GetWindowPlacement(window, &before.placement)) return false;
    fullscreenWindows()[window] = before;
    SetWindowLongPtrW(window, GWL_STYLE, before.style & ~static_cast<LONG_PTR>(WS_CAPTION | WS_THICKFRAME));
    SetWindowLongPtrW(window, GWL_EXSTYLE,
                      before.exStyle & ~static_cast<LONG_PTR>(WS_EX_DLGMODALFRAME | WS_EX_WINDOWEDGE | WS_EX_CLIENTEDGE | WS_EX_STATICEDGE));
    return place(window, monitor.rcMonitor);
}

bool leave(HWND window) {
    const auto found = fullscreenWindows().find(window);
    if (found == fullscreenWindows().end()) return true;
    const Before before = found->second;
    fullscreenWindows().erase(found);
    SetWindowLongPtrW(window, GWL_STYLE, (GetWindowLongPtrW(window, GWL_STYLE) & ~static_cast<LONG_PTR>(WS_CAPTION | WS_THICKFRAME)) |
                                             (before.style & (WS_CAPTION | WS_THICKFRAME)));
    SetWindowLongPtrW(window, GWL_EXSTYLE, before.exStyle);
    if (IsIconic(window)) {
        // 最小化着的窗口移动不了，只能改它还原以后的位置。
        WINDOWPLACEMENT placement = before.placement;
        placement.showCmd = SW_SHOWMINNOACTIVE;
        return SetWindowPlacement(window, &placement) != FALSE;
    }
    return place(window, before.bounds);
}

}  // namespace

bool setBorderlessFullscreen(HWND window, bool fullscreen) {
    HWND top = GetAncestor(window, GA_ROOT);
    if (top == nullptr) return false;
    return fullscreen ? enter(top) : leave(top);
}

}  // namespace gorc::platform::windows
