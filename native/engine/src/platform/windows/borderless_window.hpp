// Windows 的无边框全屏（docs/02 §3.4）：去掉标题栏与边框，铺满窗口所在的显示器，任务栏由系统自动让开。
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace gorc::platform::windows {

/**
 * 进入或退出全屏；退出时恢复进入前的边框、位置与大小。[window] 可以是窗口里的任一层。窗口最大化时由调用方先还原。
 * 已经在那个状态时什么也不做。只在 AWT 事件线程上调用。
 */
bool setBorderlessFullscreen(HWND window, bool fullscreen);

}  // namespace gorc::platform::windows
