// Windows 隐私屏（docs/01 §8.4、ADR-034）：每块显示器上盖一个置顶的分层窗口，鼠标事件穿过它，对方注入的点击照常落到
// 下面的窗口；用 WDA_EXCLUDEFROMCAPTURE 排除在桌面复制之外，主控端看到的仍是真实桌面。
//
// WDA_EXCLUDEFROMCAPTURE 从 Windows 10 2004（内部版本 19041）开始有。更早的系统把同一个值当成“采集时显示为黑块”，
// 主控端就什么都看不到了，所以先看版本，不支持就不提供。
// 开始菜单、搜索与通知在系统自己的更高层级上，普通应用的置顶窗口盖不住，打开时会露出来（docs/01 §8.4 写明）。
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <condition_variable>
#include <cstring>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"
#include "platform/windows/display_windows.hpp"
#include "privacy/privacy_screen.hpp"
#include "util/log.hpp"

#ifndef WDA_EXCLUDEFROMCAPTURE
#define WDA_EXCLUDEFROMCAPTURE 0x00000011
#endif

namespace gorc::privacy {
namespace {

constexpr const char *kTag = "privacy";
constexpr wchar_t kWindowClass[] = L"GoRCPrivacyScreen";
constexpr DWORD kFirstSupportedBuild = 19041;
constexpr UINT_PTR kOrderTimer = 1;
constexpr UINT kOrderIntervalMs = 500;
constexpr UINT kRunTask = WM_APP + 1;

struct Picture {
    std::vector<uint8_t> bgra;
    int width = 0;
    int height = 0;
};

// 窗口与图都只在窗口线程上访问。
std::map<HWND, Picture> pictures;
std::map<int64_t, HWND> covers;

DWORD windowsBuild() {
    // GetVersionEx 会按清单文件谎报版本，RtlGetVersion 不会。
    using RtlGetVersionFunction = LONG(WINAPI *)(PRTL_OSVERSIONINFOW);
    HMODULE ntdll = GetModuleHandleW(L"ntdll.dll");
    if (ntdll == nullptr) return 0;
    auto query = reinterpret_cast<RtlGetVersionFunction>(reinterpret_cast<void *>(GetProcAddress(ntdll, "RtlGetVersion")));
    RTL_OSVERSIONINFOW info{};
    info.dwOSVersionInfoSize = sizeof(info);
    return query != nullptr && query(&info) == 0 ? info.dwBuildNumber : 0;
}

void paint(HWND window) {
    PAINTSTRUCT paintInfo{};
    HDC dc = BeginPaint(window, &paintInfo);
    const auto found = pictures.find(window);
    if (dc != nullptr && found != pictures.end()) {
        const Picture &picture = found->second;
        RECT client{};
        GetClientRect(window, &client);
        BITMAPINFO info{};
        info.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        info.bmiHeader.biWidth = picture.width;
        info.bmiHeader.biHeight = -picture.height;  // 自上而下
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        info.bmiHeader.biCompression = BI_RGB;
        SetStretchBltMode(dc, HALFTONE);
        SetBrushOrgEx(dc, 0, 0, nullptr);
        StretchDIBits(dc, 0, 0, client.right, client.bottom, 0, 0, picture.width, picture.height, picture.bgra.data(), &info,
                      DIB_RGB_COLORS, SRCCOPY);
    }
    EndPaint(window, &paintInfo);
}

struct ZOrder {
    std::vector<HWND> own;  // 本进程的其他置顶窗口：被控浮条、确认窗口
    bool wrong = false;     // 有别的窗口在隐私屏之上，或浮条在它之下
    bool coverSeen = false;
};

BOOL CALLBACK inspect(HWND window, LPARAM data) {
    auto &order = *reinterpret_cast<ZOrder *>(data);
    if (!IsWindowVisible(window) || (GetWindowLongPtrW(window, GWL_EXSTYLE) & WS_EX_TOPMOST) == 0) return TRUE;
    if (pictures.count(window) != 0) {
        order.coverSeen = true;
        return TRUE;
    }
    DWORD process = 0;
    GetWindowThreadProcessId(window, &process);
    if (process == GetCurrentProcessId()) {
        order.own.push_back(window);
        if (order.coverSeen) order.wrong = true;
    } else if (!order.coverSeen) {
        order.wrong = true;
    }
    return TRUE;
}

/** 隐私屏压在别的置顶窗口（任务栏等）之上，本应用的“正在被控制 · 断开”浮条再压在隐私屏之上（docs/01 §3）。 */
void keepOrder() {
    ZOrder order;
    EnumWindows(inspect, reinterpret_cast<LPARAM>(&order));  // 从上到下
    if (!order.wrong) return;
    constexpr UINT kFlags = SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_NOOWNERZORDER | SWP_ASYNCWINDOWPOS;
    for (const auto &entry : covers) SetWindowPos(entry.second, HWND_TOPMOST, 0, 0, 0, 0, kFlags);
    for (auto it = order.own.rbegin(); it != order.own.rend(); ++it) SetWindowPos(*it, HWND_TOPMOST, 0, 0, 0, 0, kFlags);
}

LRESULT CALLBACK windowProcedure(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
    switch (message) {
        case WM_PAINT:
            paint(window);
            return 0;
        case WM_ERASEBKGND:
            return 1;
        case WM_TIMER:
            if (wparam == kOrderTimer) keepOrder();
            return 0;
        case WM_MOUSEACTIVATE:
            return MA_NOACTIVATE;
        default:
            return DefWindowProcW(window, message, wparam, lparam);
    }
}

/** 窗口由创建它的线程处理消息：单独一个线程，第一次用时启动，之后一直留着。 */
class WindowThread {
public:
    WindowThread() {
        std::unique_lock<std::mutex> lock(mutex_);
        thread_ = std::thread([this] { loop(); });
        thread_.detach();  // 进程退出时随之结束；引擎 DLL 不会中途卸载
        ready_.wait(lock, [this] { return id_ != 0; });
    }

    int run(std::function<int()> body) {
        struct Task {
            std::function<int()> body;
            std::mutex mutex;
            std::condition_variable done;
            bool finished = false;
            int result = GORC_ERR_INTERNAL;
        };
        auto task = std::make_shared<Task>();
        task->body = std::move(body);
        auto *posted = new std::function<void()>([task] {
            const int result = task->body();
            std::lock_guard<std::mutex> lock(task->mutex);
            task->result = result;
            task->finished = true;
            task->done.notify_all();
        });
        if (!PostThreadMessageW(id_, kRunTask, 0, reinterpret_cast<LPARAM>(posted))) {
            delete posted;
            return GORC_ERR_INTERNAL;
        }
        std::unique_lock<std::mutex> lock(task->mutex);
        const bool finished = task->done.wait_for(lock, std::chrono::seconds(5), [&] { return task->finished; });
        return finished ? task->result : GORC_ERR_TIMEOUT;
    }

private:
    void loop() {
        MSG message{};
        PeekMessageW(&message, nullptr, WM_USER, WM_USER, PM_NOREMOVE);  // 建好消息队列，之后的投递才收得到
        WNDCLASSEXW windowClass{};
        windowClass.cbSize = sizeof(windowClass);
        windowClass.lpfnWndProc = windowProcedure;
        windowClass.hInstance = GetModuleHandleW(nullptr);
        // 32512 即 IDC_ARROW：工程没有定义 UNICODE，那个宏展开成窄字符指针，传不进 LoadCursorW。
        windowClass.hCursor = LoadCursorW(nullptr, MAKEINTRESOURCEW(32512));
        windowClass.lpszClassName = kWindowClass;
        RegisterClassExW(&windowClass);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            id_ = GetCurrentThreadId();
        }
        ready_.notify_all();
        while (GetMessageW(&message, nullptr, 0, 0) > 0) {
            if (message.hwnd == nullptr && message.message == kRunTask) {
                std::unique_ptr<std::function<void()>> task(reinterpret_cast<std::function<void()> *>(message.lParam));
                (*task)();
                continue;
            }
            TranslateMessage(&message);
            DispatchMessageW(&message);
        }
    }

    std::mutex mutex_;
    std::condition_variable ready_;
    std::thread thread_;
    DWORD id_ = 0;
};

WindowThread &windowThread() {
    static auto *instance = new WindowThread();  // 不析构：进程退出时线程可能还在用
    return *instance;
}

void closeCover(HWND window) {
    pictures.erase(window);
    DestroyWindow(window);
}

int closeAll() {
    for (const auto &entry : covers) closeCover(entry.second);
    covers.clear();
    return GORC_OK;
}

HWND createCover(const RECT &area) {
    HWND window = CreateWindowExW(WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW,
                                  kWindowClass, L"", WS_POPUP, area.left, area.top, area.right - area.left,
                                  area.bottom - area.top, nullptr, nullptr, GetModuleHandleW(nullptr), nullptr);
    if (window == nullptr) return nullptr;
    // 显示之前就排除，画面里不会闪一下。
    if (!SetLayeredWindowAttributes(window, 0, 255, LWA_ALPHA) || !SetWindowDisplayAffinity(window, WDA_EXCLUDEFROMCAPTURE)) {
        log::warn(kTag, "无法把隐私屏排除在采集之外（" + std::to_string(GetLastError()) + "），不显示");
        DestroyWindow(window);
        return nullptr;
    }
    return window;
}

struct Request {
    int64_t displayId = 0;
    Picture picture;
};

int apply(std::vector<Request> &requests) {
    std::map<int64_t, HWND> kept;
    for (Request &request : requests) {
        RECT area{};
        if (!win::findMonitor(request.displayId, area)) continue;  // 刚被拔掉
        const auto existing = covers.find(request.displayId);
        HWND window = existing != covers.end() ? existing->second : createCover(area);
        if (window == nullptr) {
            for (const auto &entry : kept) covers[entry.first] = entry.second;
            closeAll();
            return GORC_ERR_INTERNAL;
        }
        pictures[window] = std::move(request.picture);
        kept[request.displayId] = window;
        covers.erase(request.displayId);
        SetWindowPos(window, HWND_TOPMOST, area.left, area.top, area.right - area.left, area.bottom - area.top,
                     SWP_NOACTIVATE | SWP_SHOWWINDOW);
        InvalidateRect(window, nullptr, FALSE);
        UpdateWindow(window);
    }
    closeAll();  // 剩下的是已经不需要的
    covers = std::move(kept);
    if (covers.empty()) return GORC_ERR_NOT_FOUND;
    SetTimer(covers.begin()->second, kOrderTimer, kOrderIntervalMs, nullptr);
    keepOrder();
    return GORC_OK;
}

}  // namespace

bool supported() {
    static const bool result = windowsBuild() >= kFirstSupportedBuild;
    return result;
}

int show(const std::vector<Cover> &requested) {
    auto requests = std::make_shared<std::vector<Request>>();
    for (const Cover &cover : requested) {
        Request request;
        request.displayId = cover.displayId;
        request.picture.width = cover.width;
        request.picture.height = cover.height;
        request.picture.bgra.assign(cover.bgra,
                                    cover.bgra + static_cast<size_t>(cover.width) * static_cast<size_t>(cover.height) * 4);
        requests->push_back(std::move(request));
    }
    return windowThread().run([requests] { return apply(*requests); });
}

int hide() {
    if (!supported()) return GORC_ERR_NOT_SUPPORTED;
    return windowThread().run([] { return closeAll(); });
}

bool lockSupported() { return true; }

int lockSession() { return LockWorkStation() ? GORC_OK : GORC_ERR_INTERNAL; }

}  // namespace gorc::privacy
