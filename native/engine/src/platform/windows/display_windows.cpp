// Windows 显示器枚举（engine.h 的 gorc_display_list，docs/04 §7）：EnumDisplayMonitors 给出位置与主显示器，
// EnumDisplaySettings 给出像素尺寸与刷新率，GetDpiForMonitor 给出缩放，名称取显示器的友好名（如“DELL U2720Q”）。
#include "platform/windows/display_windows.hpp"

#include <cwchar>
#include <map>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "video/display.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::win {
namespace {

constexpr wchar_t kDevicePrefix[] = L"\\\\.\\DISPLAY";

struct Monitor {
    HMONITOR handle = nullptr;
    MONITORINFOEXW info{};
};

BOOL CALLBACK collectMonitor(HMONITOR monitor, HDC, LPRECT, LPARAM data) {
    Monitor entry;
    entry.handle = monitor;
    entry.info.cbSize = sizeof(entry.info);
    if (GetMonitorInfoW(monitor, &entry.info)) reinterpret_cast<std::vector<Monitor> *>(data)->push_back(entry);
    return TRUE;
}

std::vector<Monitor> monitors() {
    std::vector<Monitor> found;
    EnumDisplayMonitors(nullptr, nullptr, collectMonitor, reinterpret_cast<LPARAM>(&found));
    return found;
}

std::string toUtf8(const wchar_t *text) {
    const int size = WideCharToMultiByte(CP_UTF8, 0, text, -1, nullptr, 0, nullptr, nullptr);
    if (size <= 1) return {};
    std::string result(static_cast<size_t>(size), '\0');
    WideCharToMultiByte(CP_UTF8, 0, text, -1, result.data(), size, nullptr, nullptr);
    result.resize(static_cast<size_t>(size - 1));
    return result;
}

/** GDI 设备名（\\.\DISPLAYn）→ 显示器友好名；取不到时为空表，界面改用序号与分辨率。 */
std::map<std::wstring, std::wstring> friendlyNames() {
    std::map<std::wstring, std::wstring> names;
    UINT32 pathCount = 0;
    UINT32 modeCount = 0;
    if (GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &pathCount, &modeCount) != ERROR_SUCCESS) return names;
    std::vector<DISPLAYCONFIG_PATH_INFO> paths(pathCount);
    std::vector<DISPLAYCONFIG_MODE_INFO> modes(modeCount);
    if (QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, &pathCount, paths.data(), &modeCount, modes.data(), nullptr) !=
        ERROR_SUCCESS) {
        return names;
    }
    for (UINT32 i = 0; i < pathCount; ++i) {
        DISPLAYCONFIG_SOURCE_DEVICE_NAME source{};
        source.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME;
        source.header.size = sizeof(source);
        source.header.adapterId = paths[i].sourceInfo.adapterId;
        source.header.id = paths[i].sourceInfo.id;
        DISPLAYCONFIG_TARGET_DEVICE_NAME target{};
        target.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME;
        target.header.size = sizeof(target);
        target.header.adapterId = paths[i].targetInfo.adapterId;
        target.header.id = paths[i].targetInfo.id;
        if (DisplayConfigGetDeviceInfo(&source.header) == ERROR_SUCCESS &&
            DisplayConfigGetDeviceInfo(&target.header) == ERROR_SUCCESS && target.monitorFriendlyDeviceName[0] != L'\0') {
            names[source.viewGdiDeviceName] = target.monitorFriendlyDeviceName;
        }
    }
    return names;
}

/** 显示器缩放（DPI / 96 × 100）。GetDpiForMonitor 在 Shcore.dll（Windows 8.1 起），运行时加载，取不到按 100%。 */
int scalePercent(HMONITOR monitor) {
    using GetDpiForMonitorFunction = HRESULT(WINAPI *)(HMONITOR, int, UINT *, UINT *);
    static const GetDpiForMonitorFunction getDpi = [] {
        const HMODULE module = LoadLibraryW(L"Shcore.dll");
        return module != nullptr ? reinterpret_cast<GetDpiForMonitorFunction>(GetProcAddress(module, "GetDpiForMonitor"))
                                 : nullptr;
    }();
    UINT dpiX = 0;
    UINT dpiY = 0;
    constexpr int kEffectiveDpi = 0;  // MDT_EFFECTIVE_DPI
    if (getDpi != nullptr && SUCCEEDED(getDpi(monitor, kEffectiveDpi, &dpiX, &dpiY)) && dpiX > 0) {
        return MulDiv(static_cast<int>(dpiX), 100, 96);
    }
    return 100;
}

}  // namespace

int64_t displayIdFromDeviceName(const wchar_t *deviceName) {
    const size_t prefix = std::wcslen(kDevicePrefix);
    if (deviceName == nullptr || std::wcsncmp(deviceName, kDevicePrefix, prefix) != 0) return 0;
    int64_t id = 0;
    for (const wchar_t *digit = deviceName + prefix; *digit >= L'0' && *digit <= L'9'; ++digit) {
        id = id * 10 + (*digit - L'0');
        if (id > INT32_MAX) return 0;
    }
    return id;
}

bool findMonitor(int64_t displayId, RECT &rect) {
    for (const Monitor &monitor : monitors()) {
        const bool primary = (monitor.info.dwFlags & MONITORINFOF_PRIMARY) != 0;
        if (displayId == 0 ? primary : displayIdFromDeviceName(monitor.info.szDevice) == displayId) {
            rect = monitor.info.rcMonitor;
            return true;
        }
    }
    return false;
}

}  // namespace gorc::win

namespace gorc::video {

int listDisplays(std::vector<DisplayInfo> &out) {
    const auto names = gorc::win::friendlyNames();
    for (const auto &monitor : gorc::win::monitors()) {
        const MONITORINFOEXW &info = monitor.info;
        DisplayInfo display;
        display.id = gorc::win::displayIdFromDeviceName(info.szDevice);
        if (display.id == 0) continue;
        display.x = info.rcMonitor.left;
        display.y = info.rcMonitor.top;
        display.width = info.rcMonitor.right - info.rcMonitor.left;
        display.height = info.rcMonitor.bottom - info.rcMonitor.top;
        display.refreshRate = kDefaultRefreshRate;
        DEVMODEW mode{};
        mode.dmSize = sizeof(mode);
        if (EnumDisplaySettingsW(info.szDevice, ENUM_CURRENT_SETTINGS, &mode)) {
            // 显示模式的尺寸总是物理像素，与进程的 DPI 感知方式无关。
            display.width = static_cast<int>(mode.dmPelsWidth);
            display.height = static_cast<int>(mode.dmPelsHeight);
            // 0、1 表示“硬件默认”，按默认值处理。
            if (mode.dmDisplayFrequency > 1) display.refreshRate = static_cast<int>(mode.dmDisplayFrequency);
        }
        display.scalePercent = gorc::win::scalePercent(monitor.handle);
        display.primary = (info.dwFlags & MONITORINFOF_PRIMARY) != 0;
        if (auto name = names.find(info.szDevice); name != names.end()) display.name = gorc::win::toUtf8(name->second.c_str());
        out.push_back(std::move(display));
    }
    return GORC_OK;
}

}  // namespace gorc::video
