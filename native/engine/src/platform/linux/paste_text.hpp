// 输入键盘上没有的文字（ADR-036）：临时放进剪贴板，让焦点所在的程序粘贴，再放回原来的内容。
#pragma once

#include <functional>
#include <string>

namespace gorc::linux_desktop {

/**
 * 输入 text；paste 由调用方实现，发出“粘贴”的按键。返回前等目标程序取走文字（最多约 1 秒）。
 * viaWayland 为 true 时先等桌面把新的剪贴板同步给 Wayland 程序。
 * 连不上 X 服务器（XWayland）时返回 false，什么也没做。只在注入线程上调用，调用之间已串行。
 */
bool pasteText(const std::string &text, const std::function<void()> &paste, bool viaWayland);

}  // namespace gorc::linux_desktop
