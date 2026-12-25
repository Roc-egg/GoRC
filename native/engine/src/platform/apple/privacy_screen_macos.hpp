// macOS 隐私屏与屏幕采集之间的约定：采集按窗口编号把盖住屏幕的窗口排除在外（ADR-034）。
#pragma once

#include <CoreGraphics/CoreGraphics.h>

#include <vector>

namespace gorc::privacy::apple {

/** 正盖在屏幕上的窗口编号；采集建立内容过滤器时排除它们。 */
std::vector<CGWindowID> coverWindows();

}  // namespace gorc::privacy::apple

namespace gorc::video::apple {

/** 让正在进行的屏幕采集按 coverWindows() 更新内容过滤器，返回时已生效；有一路没有更新成功返回 false。 */
bool refreshCaptureFilters();

}  // namespace gorc::video::apple
