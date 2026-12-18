// 显示器枚举（engine.h 的 gorc_display_list，docs/04 §7）。各平台实现放在 platform/<平台>/display_*，
// 没有实现的平台由 platform/video_source_unsupported.cpp 与 video_renderer_unsupported.cpp 返回 GORC_ERR_NOT_SUPPORTED。
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace gorc::video {

struct DisplayInfo {
    /** macOS 为 CGDirectDisplayID，Windows 为 \\.\DISPLAYn 的 n；连接期间不变。 */
    int64_t id = 0;
    int x = 0;  // 桌面上的位置（macOS 为点，Windows 为像素），只用于排列
    int y = 0;
    int width = 0;  // 像素
    int height = 0;
    int refreshRate = 0;
    int scalePercent = 100;
    bool primary = false;
    std::string name;  // UTF-8，可为空
};

/** 枚举可采集的显示器（顺序不限，API 层统一排序）。 */
int listDisplays(std::vector<DisplayInfo> &out);

/** 显示器是否存在；0 表示主显示器，总是存在。 */
inline bool displayExists(int64_t displayId) {
    if (displayId == 0) return true;
    std::vector<DisplayInfo> displays;
    if (listDisplays(displays) != 0) return false;
    for (const DisplayInfo &display : displays) {
        if (display.id == displayId) return true;
    }
    return false;
}

}  // namespace gorc::video
