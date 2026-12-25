// 桌面会话的类型：Wayland 与 X11 走两套采集与输入（ADR-036）。
#pragma once

namespace gorc::linux_desktop {

/** 现在是不是 Wayland 会话；与 Kotlin 的 isWaylandSession() 用同样的判断。 */
bool isWayland();

}  // namespace gorc::linux_desktop
