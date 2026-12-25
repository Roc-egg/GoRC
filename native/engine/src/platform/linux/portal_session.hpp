// xdg-desktop-portal 的远程控制会话（ADR-036）：Wayland 上共享屏幕与模拟输入都要经它，由用户在系统弹窗里允许。
// 一个进程一个会话，画面与输入共用；被控会话真正结束时才关闭（断线重连不重新弹窗）。
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace gorc::linux_desktop {

/** 用户允许共享的一块显示器。 */
struct PortalStream {
    int64_t id = 0;       // 从 1 起的序号，同一会话里不变
    uint32_t node = 0;    // PipeWire 节点
    int x = 0;            // 逻辑坐标（受缩放影响），只用于排列
    int y = 0;
    int width = 0;        // 逻辑尺寸
    int height = 0;
    int inputWidth = 0;   // 注入指针时的坐标范围，见 PortalSession::setFrameSize
    int inputHeight = 0;
};

class PortalSession {
public:
    static PortalSession &instance();

    /** 会话已建立、用户已允许。 */
    bool active();
    /** 弹出系统授权（有保存的授权时直接通过）；不阻塞，结果稍后用 active() 查。已经在进行时什么也不做。 */
    void request();
    /** 收回共享；系统的共享提示随之消失。 */
    void close();

    std::vector<PortalStream> streams();
    /**
     * 采集到的画面有多大（像素）。规范说指针坐标用逻辑坐标，GNOME 的实现却按像素解释（再除以缩放），
     * 系统缩放不是 100% 时两者不同；其他桌面按规范来。
     */
    void setFrameSize(uint32_t node, int width, int height);
    /** 打开 PipeWire 连接；每条采集管线要各开一个。失败返回 -1，成功后描述符归调用方。 */
    int openPipeWire();

    /** 用户允许了远程操作（弹窗里可以只允许看）。 */
    bool canControl();
    /** 以下都不等结果，由会话自己的线程按顺序送出。 */
    void pointer(uint32_t node, double x, double y);
    void button(int code, bool pressed);
    void axis(double deltaX, double deltaY);
    void axisSteps(int axis, int steps);
    void keycode(int code, bool pressed);

    /** 授权凭据存在哪个目录；没有设置时不保存，每次都要弹窗。 */
    void setDirectory(const std::string &directory);

private:
    PortalSession();
    struct State;
    State *state_;  // 进程退出时不析构：工作线程可能还在用
};

}  // namespace gorc::linux_desktop
