// X11 会话的公共工具（ADR-036）：连接、显示器区域。每个用到的地方各开一条连接并自己加锁：
// Xlib 的一条连接不能多线程同时用，与 AWT 共用更不行。
#pragma once

#include <X11/Xlib.h>

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace gorc::x11 {

struct CloseDisplay {
    void operator()(Display *display) const { XCloseDisplay(display); }
};
using Connection = std::unique_ptr<Display, CloseDisplay>;

/** 打开一条新连接；没有 X 服务器时为空。同时装好错误处理：Xlib 默认遇到任何错误都直接退出进程。 */
Connection connect();

struct Monitor {
    int64_t id = 0;  // 名称的哈希：插拔别的显示器时不变，比序号可靠
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
    int refreshRate = 0;
    bool primary = false;
    std::string name;
};

/** 现在接着的显示器（XRandR），主显示器在前。 */
std::vector<Monitor> monitors(Display *display);

/** id 为 0 时取主显示器；找不到返回 false。 */
bool findMonitor(Display *display, int64_t id, Monitor &out);

}  // namespace gorc::x11
