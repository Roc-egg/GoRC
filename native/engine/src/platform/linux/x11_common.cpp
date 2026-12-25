#include "platform/linux/x11_common.hpp"

#include <X11/extensions/Xrandr.h>

#include <algorithm>
#include <cmath>
#include <mutex>
#include <set>
#include <string>

#include "util/log.hpp"

namespace gorc::x11 {
namespace {

constexpr const char *kTag = "x11";

std::mutex ownMutex;
std::set<Display *> own;  // ownMutex 保护
XErrorHandler previousHandler = nullptr;

/** 我们自己的连接上的错误（窗口、显示器刚好消失）只记日志，由调用方按返回值处理；别人的连接交还原来的处理函数。 */
int onError(Display *display, XErrorEvent *event) {
    bool ours = false;
    {
        std::lock_guard<std::mutex> lock(ownMutex);
        ours = own.count(display) != 0;
    }
    if (ours) {
        log::debug(kTag, "X11 错误 " + std::to_string(event->error_code) + "（请求 " + std::to_string(event->request_code) + "）");
        return 0;
    }
    return previousHandler != nullptr ? previousHandler(display, event) : 0;
}

/** FNV-1a；结果取 53 位以内的正数，经 JSON 与 Kotlin 的 Long 都不丢精度。 */
int64_t hashName(const std::string &name) {
    uint64_t hash = 1469598103934665603ull;
    for (const char c : name) hash = (hash ^ static_cast<unsigned char>(c)) * 1099511628211ull;
    return static_cast<int64_t>((hash & 0x1FFFFFFFFFFFFFull) | 1);
}

int refreshRateOf(XRRScreenResources *resources, RRMode mode) {
    for (int i = 0; i < resources->nmode; ++i) {
        const XRRModeInfo &info = resources->modes[i];
        if (info.id != mode || info.hTotal == 0 || info.vTotal == 0) continue;
        double lines = info.vTotal;
        if ((info.modeFlags & RR_DoubleScan) != 0) lines *= 2;
        if ((info.modeFlags & RR_Interlace) != 0) lines /= 2;
        return static_cast<int>(std::lround(static_cast<double>(info.dotClock) / (info.hTotal * lines)));
    }
    return 0;
}

}  // namespace

Connection connect() {
    static std::once_flag once;
    std::call_once(once, [] { XInitThreads(); });
    Display *display = XOpenDisplay(nullptr);
    if (display == nullptr) return nullptr;
    std::lock_guard<std::mutex> lock(ownMutex);
    // AWT 会在自己初始化时换掉处理函数，所以每次都确认一下是不是我们的。
    XErrorHandler current = XSetErrorHandler(onError);
    if (current != onError) previousHandler = current;
    own.insert(display);
    return Connection(display);
}

std::vector<Monitor> monitors(Display *display) {
    std::vector<Monitor> result;
    int eventBase = 0;
    int errorBase = 0;
    const Window root = DefaultRootWindow(display);
    if (XRRQueryExtension(display, &eventBase, &errorBase)) {
        int count = 0;
        XRRMonitorInfo *infos = XRRGetMonitors(display, root, True, &count);
        XRRScreenResources *resources = XRRGetScreenResourcesCurrent(display, root);
        for (int i = 0; infos != nullptr && i < count; ++i) {
            Monitor monitor;
            char *name = XGetAtomName(display, infos[i].name);
            monitor.name = name != nullptr ? name : "";
            if (name != nullptr) XFree(name);
            monitor.id = hashName(monitor.name);
            monitor.x = infos[i].x;
            monitor.y = infos[i].y;
            monitor.width = infos[i].width;
            monitor.height = infos[i].height;
            monitor.primary = infos[i].primary != 0;
            if (resources != nullptr && infos[i].noutput > 0) {
                XRROutputInfo *output = XRRGetOutputInfo(display, resources, infos[i].outputs[0]);
                if (output != nullptr && output->crtc != None) {
                    XRRCrtcInfo *crtc = XRRGetCrtcInfo(display, resources, output->crtc);
                    if (crtc != nullptr) {
                        monitor.refreshRate = refreshRateOf(resources, crtc->mode);
                        XRRFreeCrtcInfo(crtc);
                    }
                }
                if (output != nullptr) XRRFreeOutputInfo(output);
            }
            if (monitor.width > 0 && monitor.height > 0) result.push_back(std::move(monitor));
        }
        if (resources != nullptr) XRRFreeScreenResources(resources);
        if (infos != nullptr) XRRFreeMonitors(infos);
    }
    if (result.empty()) {
        // 没有 XRandR（部分虚拟 X 服务器）：整个屏幕当成一块。
        Monitor monitor;
        monitor.name = "screen";
        monitor.id = hashName(monitor.name);
        monitor.width = DisplayWidth(display, DefaultScreen(display));
        monitor.height = DisplayHeight(display, DefaultScreen(display));
        result.push_back(std::move(monitor));
    }
    const bool marked = std::any_of(result.begin(), result.end(), [](const Monitor &m) { return m.primary; });
    if (!marked) result.front().primary = true;
    std::stable_partition(result.begin(), result.end(), [](const Monitor &m) { return m.primary; });
    return result;
}

bool findMonitor(Display *display, int64_t id, Monitor &out) {
    for (Monitor &monitor : monitors(display)) {
        if (id == 0 ? monitor.primary : monitor.id == id) {
            out = std::move(monitor);
            return true;
        }
    }
    return false;
}

}  // namespace gorc::x11
