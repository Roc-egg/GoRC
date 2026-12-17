// Windows 显示器工具（docs/04 §7）：采集（video_source_windows.cpp）与输入注入（input_windows.cpp）共用，
// 两边对“显示器 id”的理解一致——\\.\DISPLAYn 的 n。
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <cstdint>

namespace gorc::win {

/** \\.\DISPLAYn 的 n；格式不对返回 0。 */
int64_t displayIdFromDeviceName(const wchar_t *deviceName);

/**
 * 显示器在虚拟桌面上的区域（像素；进程按显示器感知 DPI，AWT 启动时已设置）。displayId 为 0 时找主显示器。
 * 找不到返回 false。
 */
bool findMonitor(int64_t displayId, RECT &rect);

}  // namespace gorc::win
