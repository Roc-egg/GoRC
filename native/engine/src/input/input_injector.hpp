// 输入注入的平台接口（engine.h 的 gorc_input_*）。参数范围由 api/input.cpp 校验，平台实现只处理合法输入；
// macOS 在 platform/apple/input_macos.mm，其余平台暂由 platform/input_unsupported.cpp 返回 GORC_ERR_NOT_SUPPORTED。
#pragma once

#include <cstdint>

namespace gorc::input {

/** 归一化坐标上限（docs/03 §9.3）。 */
constexpr int kCoordinateMax = 65535;
/** 按钮位图的有效位：左、右、中、后退、前进。 */
constexpr int kButtonMask = 0x1F;
/** Text 帧的字节上限（docs/03 §9.3）。 */
constexpr int kMaxTextBytes = 1024;

int permission(bool request);
int pointer(int x, int y, int buttons);
int wheel(int deltaX, int deltaY);
int key(int usage, bool pressed, int modifiers);
int text(const char *utf8);
int reset();
/** 之后的指针坐标映射到 displayId（0 为主显示器）；显示器不存在返回 GORC_ERR_NOT_FOUND。 */
int setDisplay(int64_t displayId);
/** 注入眼下为什么不起作用，GORC_INPUT_OBSTACLE_*。 */
int obstacle();

}  // namespace gorc::input
