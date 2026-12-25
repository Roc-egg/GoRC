// Linux 的 X11 全流程（ADR-036）：真实屏幕采集 → 编码 → 传输 → 解码 → 画进窗口，以及 XTest 键鼠与文字、光标读取。
//
// 会移动鼠标、敲键盘并盖住屏幕，不能在有人用的桌面上跑：只有环境变量 GORC_TEST_DISPLAY 指明了专用的 X 服务器才执行，
// 否则跳过。用法（tools/native/build.sh 在装了 Xvfb 的 Linux 主机上就是这样跑的）：
//   xvfb-run -a -s "-screen 0 1280x800x24" sh -c 'GORC_TEST_DISPLAY=$DISPLAY ctest -R x11'
//
// 屏幕 1280×800：左上角是四色的图案窗口（被采集），右下角是画面窗口（主控端画在这里）。画面窗口正好是屏幕的一半，
// 图案在画面里的位置可以直接算出来，逐个象限核对颜色，采集、色彩转换、缩放与呈现有一处不对就会失败。
#include <X11/XKBlib.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/extensions/Xrandr.h>
#include <X11/keysym.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"

namespace {

constexpr int kSkipped = 77;
constexpr int kScreenWidth = 1280;
constexpr int kScreenHeight = 800;
constexpr int kPatternSize = 400;

struct Color {
    int red;
    int green;
    int blue;
};

const Color kFirst[4] = {{200, 40, 40}, {40, 180, 60}, {40, 60, 200}, {128, 128, 128}};
const Color kSecond[4] = {{230, 230, 230}, {200, 40, 40}, {20, 20, 20}, {220, 180, 30}};

struct Side {
    gorc_peer *peer = nullptr;
    Side *other = nullptr;
    std::mutex mutex;
    std::condition_variable changed;
    int state = -1;
};

void onLocalCandidate(void *user, const char *candidate, const char *mid) {
    gorc_peer_add_remote_candidate(static_cast<Side *>(user)->other->peer, candidate, mid);
}

void onStateChanged(void *user, int state) {
    auto *side = static_cast<Side *>(user);
    {
        std::lock_guard<std::mutex> lock(side->mutex);
        side->state = state;
    }
    side->changed.notify_all();
}

void onLog(int, const char *tag, const char *message, void *) { std::printf("[%s] %s\n", tag, message); }

bool fail(const std::string &message) {
    std::fprintf(stderr, "失败：%s\n", message.c_str());
    return false;
}

bool eventually(const std::function<bool()> &predicate, int timeoutMs) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (!predicate()) {
        if (std::chrono::steady_clock::now() > deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    return true;
}

bool create(Side &side, int role) {
    static const gorc_channel_spec channels[] = {{0, "gorc-control", 1, -1}};
    gorc_peer_config config{};
    config.role = role;
    config.channels = channels;
    config.channel_count = 1;
    config.bind_address = "127.0.0.1";
    gorc_peer_callbacks callbacks{};
    callbacks.on_local_candidate = onLocalCandidate;
    callbacks.on_state_changed = onStateChanged;
    return gorc_peer_create(&config, &callbacks, &side, &side.peer) == GORC_OK;
}

bool connect(Side &controller, Side &controlled) {
    controller.other = &controlled;
    controlled.other = &controller;
    if (!create(controller, GORC_PEER_ROLE_CONTROLLER) || !create(controlled, GORC_PEER_ROLE_CONTROLLED)) return false;
    char *offer = nullptr;
    char *answer = nullptr;
    const bool negotiated = gorc_peer_create_offer(controller.peer, &offer) == GORC_OK &&
                            gorc_peer_create_answer(controlled.peer, offer, &answer) == GORC_OK &&
                            gorc_peer_set_remote_answer(controller.peer, answer) == GORC_OK;
    gorc_free(offer);
    gorc_free(answer);
    if (!negotiated) return false;
    for (Side *side : {&controller, &controlled}) {
        std::unique_lock<std::mutex> lock(side->mutex);
        if (!side->changed.wait_for(lock, std::chrono::seconds(10), [&] { return side->state == GORC_PEER_STATE_CONNECTED; })) return false;
    }
    return true;
}

unsigned long pixelOf(const Color &color) {
    return static_cast<unsigned long>(color.red << 16 | color.green << 8 | color.blue);
}

class Stage {
public:
    explicit Stage(Display *display) : display_(display), root_(DefaultRootWindow(display)) {
        XSetWindowBackground(display_, root_, 0x101010);
        XClearWindow(display_, root_);
        pattern_ = window(0, 0, kPatternSize, kPatternSize, KeyPressMask | KeyReleaseMask | ButtonPressMask | ButtonReleaseMask);
        video_ = window(kScreenWidth / 2, kScreenHeight / 2, kScreenWidth / 2, kScreenHeight / 2, 0);
        XSync(display_, False);
        XSetInputFocus(display_, pattern_, RevertToPointerRoot, CurrentTime);
        paint(kFirst);
    }

    Display *display() const { return display_; }
    Window root() const { return root_; }
    Window pattern() const { return pattern_; }
    Window video() const { return video_; }

    void paint(const Color (&colors)[4]) {
        GC gc = XCreateGC(display_, pattern_, 0, nullptr);
        constexpr int half = kPatternSize / 2;
        for (int i = 0; i < 4; ++i) {
            XSetForeground(display_, gc, pixelOf(colors[i]));
            XFillRectangle(display_, pattern_, gc, (i % 2) * half, (i / 2) * half, half, half);
        }
        XFreeGC(display_, gc);
        XSync(display_, False);
    }

    Color at(int x, int y) {
        XImage *image = XGetImage(display_, root_, x, y, 1, 1, AllPlanes, ZPixmap);
        if (image == nullptr) return {-1, -1, -1};
        const unsigned long pixel = XGetPixel(image, 0, 0);
        XDestroyImage(image);
        return {static_cast<int>(pixel >> 16 & 0xFF), static_cast<int>(pixel >> 8 & 0xFF), static_cast<int>(pixel & 0xFF)};
    }

    /** 画面窗口占 (x, y, width, height)（屏幕坐标，已除去黑边）时，四个象限的颜色都对得上。 */
    bool shows(const Color (&colors)[4], int x, int y, int width, int height, std::string *detail = nullptr) {
        bool matches = true;
        for (int i = 0; i < 4; ++i) {
            const int sourceX = (i % 2) * kPatternSize / 2 + kPatternSize / 4;
            const int sourceY = (i / 2) * kPatternSize / 2 + kPatternSize / 4;
            const Color actual = at(x + sourceX * width / kScreenWidth, y + sourceY * height / kScreenHeight);
            // 有损编码与 8 位色彩转换的误差很小；转换矩阵用错（BT.601 / 709）时偏差在 20 以上。
            const int difference = std::max({std::abs(actual.red - colors[i].red), std::abs(actual.green - colors[i].green),
                                             std::abs(actual.blue - colors[i].blue)});
            if (difference > 10) matches = false;
            if (detail != nullptr) {
                *detail += "(" + std::to_string(actual.red) + "," + std::to_string(actual.green) + "," + std::to_string(actual.blue) + ") ";
            }
        }
        return matches;
    }

private:
    Window window(int x, int y, int width, int height, long events) {
        XSetWindowAttributes attributes{};
        attributes.override_redirect = True;  // Xvfb 里没有窗口管理器；有的话也别让它挪位置
        attributes.event_mask = events;
        const Window created = XCreateWindow(display_, root_, x, y, static_cast<unsigned>(width), static_cast<unsigned>(height), 0,
                                             CopyFromParent, InputOutput, CopyFromParent, CWOverrideRedirect | CWEventMask, &attributes);
        XMapRaised(display_, created);
        return created;
    }

    Display *display_;
    Window root_;
    Window pattern_ = None;
    Window video_ = None;
};

bool testVideo(Stage &screen, Side &controller, Side &controlled) {
    gorc_video_sender_config config{};
    config.source = GORC_VIDEO_SOURCE_SCREEN;
    config.max_long_side = kScreenWidth;
    config.fps = 60;
    config.bitrate_kbps = 20000;
    config.show_cursor = 0;
    void *target = reinterpret_cast<void *>(static_cast<uintptr_t>(screen.video()));
    if (gorc_video_receiver_start(controller.peer, target) != GORC_OK) return fail("开始接收");
    if (gorc_video_sender_start(controlled.peer, &config) != GORC_OK) return fail("开始推流");

    const auto expect = [&](const char *what, const Color(&colors)[4], int x, int y, int width, int height, int timeoutMs) {
        const auto started = std::chrono::steady_clock::now();
        if (!eventually([&] { return screen.shows(colors, x, y, width, height); }, timeoutMs)) {
            std::string detail;
            screen.shows(colors, x, y, width, height, &detail);
            return fail(std::string(what) + "：画面不对，四个象限为 " + detail);
        }
        const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - started).count();
        std::printf("%s：画面正确（%lld ms）\n", what, static_cast<long long>(elapsed));
        return true;
    };
    constexpr int halfWidth = kScreenWidth / 2;
    constexpr int halfHeight = kScreenHeight / 2;
    if (!expect("第一幅", kFirst, halfWidth, halfHeight, halfWidth, halfHeight, 10000)) return false;
    screen.paint(kSecond);
    if (!expect("换画面", kSecond, halfWidth, halfHeight, halfWidth, halfHeight, 1000)) return false;

    // 窗口改成 400×400：画面按比例缩成 400×250，上下留黑边。屏幕是静止的，不会有新的一帧来触发重画。
    XResizeWindow(screen.display(), screen.video(), 400, 400);
    XSync(screen.display(), False);
    if (!expect("改窗口大小", kSecond, halfWidth, halfHeight + 75, 400, 250, 2000)) return false;
    const Color bar = screen.at(halfWidth + 200, halfHeight + 30);
    if (std::max({bar.red, bar.green, bar.blue}) > 8) return fail("上下应是黑边");

    // 离开、回到会话页：换掉渲染目标后旧窗口不再有人画，回来时不等新的一帧就有画面。
    if (gorc_video_receiver_start(controller.peer, nullptr) != GORC_OK) return fail("取消渲染目标");
    XResizeWindow(screen.display(), screen.video(), halfWidth, halfHeight);
    XClearWindow(screen.display(), screen.video());
    XSync(screen.display(), False);
    if (gorc_video_receiver_start(controller.peer, target) != GORC_OK) return fail("恢复渲染目标");
    if (!expect("回到会话页", kSecond, halfWidth, halfHeight, halfWidth, halfHeight, 2000)) return false;

    // 改画质：编码尺寸变小，画面照旧铺满窗口。
    if (gorc_video_sender_set_target(controlled.peer, 640, 30, 4000) != GORC_OK) return fail("改画质");
    screen.paint(kFirst);
    if (!eventually(
            [&] {
                gorc_video_stats stats{};
                gorc_video_get_stats(controller.peer, &stats);
                return stats.width == 640 && stats.height == 400;
            },
            5000)) {
        return fail("改画质后没有解出 640×400");
    }
    if (!expect("改画质", kFirst, halfWidth, halfHeight, halfWidth, halfHeight, 2000)) return false;

    gorc_video_stats received{};
    gorc_video_get_stats(controller.peer, &received);
    if (received.frames_dropped != 0) return fail("丢了 " + std::to_string(received.frames_dropped) + " 帧");
    return true;
}

/** 画进画面的光标：指针移到图案的一个象限中央，那里不再是纯色。 */
bool testCursorInVideo(Stage &screen, Side &controlled) {
    constexpr int halfWidth = kScreenWidth / 2;
    constexpr int halfHeight = kScreenHeight / 2;
    if (gorc_video_sender_set_target(controlled.peer, kScreenWidth, 60, 20000) != GORC_OK) return fail("恢复画质");
    if (gorc_video_sender_show_cursor(controlled.peer, 1) != GORC_OK) return fail("让光标画进画面");
    XWarpPointer(screen.display(), None, screen.root(), 0, 0, 0, 0, kPatternSize / 4, kPatternSize / 4);
    XSync(screen.display(), False);
    if (!eventually([&] { return !screen.shows(kFirst, halfWidth, halfHeight, halfWidth, halfHeight); }, 3000)) {
        return fail("画面里没有光标");
    }
    if (gorc_video_sender_show_cursor(controlled.peer, 0) != GORC_OK) return fail("让光标离开画面");
    if (!eventually([&] { return screen.shows(kFirst, halfWidth, halfHeight, halfWidth, halfHeight); }, 3000)) {
        return fail("画面里还有光标");
    }
    gorc_cursor_state state{};
    if (gorc_cursor_get_state(0, &state) != GORC_OK || state.visible == 0) return fail("读取光标");
    const int x = state.x * (kScreenWidth - 1) / 65535;
    const int y = state.y * (kScreenHeight - 1) / 65535;
    if (std::abs(x - kPatternSize / 4) > 1 || std::abs(y - kPatternSize / 4) > 1) return fail("光标位置不对");
    std::vector<uint8_t> shape(GORC_CURSOR_SHAPE_MAX_LENGTH);
    size_t length = 0;
    if (!eventually([&] { return gorc_cursor_get_state(0, &state) == GORC_OK && state.shape_id != 0; }, 2000) ||
        gorc_cursor_copy_shape(state.shape_id, shape.data(), shape.size(), &length) != GORC_OK || length <= GORC_CURSOR_SHAPE_HEADER_LENGTH) {
        return fail("读取光标形状");
    }
    std::printf("光标：位置与形状正确，能画进画面也能去掉\n");
    return true;
}

/** 多显示器：把屏幕划成左右两块虚拟显示器，切过去只采那一块，输入坐标也相对它；拔掉后回到整个屏幕。 */
bool testDisplays(Stage &screen, Side &controlled) {
    Display *display = screen.display();
    const auto define = [&](const char *name, int x, RROutput output) {
        XRRMonitorInfo info{};
        info.name = XInternAtom(display, name, False);
        info.x = x;
        info.width = kScreenWidth / 2;
        info.height = kScreenHeight;
        info.mwidth = 170;
        info.mheight = 210;
        info.primary = x == 0 ? True : False;
        info.noutput = output == None ? 0 : 1;
        info.outputs = &output;
        XRRSetMonitor(display, screen.root(), &info);
    };
    XRRScreenResources *resources = XRRGetScreenResourcesCurrent(display, screen.root());
    const RROutput output = resources != nullptr && resources->noutput > 0 ? resources->outputs[0] : None;
    if (resources != nullptr) XRRFreeScreenResources(resources);
    if (output == None) {
        std::printf("显示器切换：这个 X 服务器没有 RandR 输出，跳过\n");
        return true;
    }
    define("GoRC-left", 0, output);
    define("GoRC-right", kScreenWidth / 2, None);
    XSync(display, False);
    gorc_display_info displays[4];
    size_t count = 0;
    if (gorc_display_list(displays, 4, &count) != GORC_OK || count != 2) return fail("应有两块显示器，实际 " + std::to_string(count));
    if (displays[0].primary == 0 || displays[1].x != kScreenWidth / 2 || displays[1].width != kScreenWidth / 2) return fail("显示器信息");
    const auto sourceIs = [&](int width) {
        return eventually(
            [&] {
                gorc_video_sender_state state{};
                return gorc_video_sender_get_state(controlled.peer, &state) == GORC_OK && state.source_width == width;
            },
            3000);
    };
    if (gorc_video_sender_select_display(controlled.peer, displays[1].id) != GORC_OK || !sourceIs(kScreenWidth / 2)) return fail("切到右边");
    if (gorc_input_set_display(displays[1].id) != GORC_OK) return fail("输入切到右边");
    gorc_input_pointer(0, 0, 0);
    Window root = None;
    Window child = None;
    int x = 0;
    int y = 0;
    int unused = 0;
    unsigned mask = 0;
    if (!eventually(
            [&] {
                XQueryPointer(display, screen.root(), &root, &child, &x, &y, &unused, &unused, &mask);
                return x == kScreenWidth / 2 && y == 0;
            },
            1000)) {
        return fail("指针应在右边那块的左上角");
    }
    XRRDeleteMonitor(display, screen.root(), XInternAtom(display, "GoRC-right", False));
    XRRDeleteMonitor(display, screen.root(), XInternAtom(display, "GoRC-left", False));
    XSync(display, False);
    if (gorc_input_set_display(0) != GORC_OK) return fail("输入切回主显示器");
    if (gorc_video_sender_select_display(controlled.peer, 0) != GORC_OK || !sourceIs(kScreenWidth)) return fail("切回主显示器");
    std::printf("显示器：枚举、切换采集与输入都正确\n");
    return true;
}

/** 等图案窗口收到一个符合条件的事件，途中的键位映射变化照应用的做法更新。 */
bool waitEvent(Stage &screen, const std::function<bool(XEvent &)> &matches, int timeoutMs) {
    return eventually(
        [&] {
            while (XPending(screen.display()) > 0) {
                XEvent event;
                XNextEvent(screen.display(), &event);
                if (event.type == MappingNotify) {
                    XRefreshKeyboardMapping(&event.xmapping);
                    continue;
                }
                if (matches(event)) return true;
            }
            return false;
        },
        timeoutMs);
}

bool testTyping(Stage &screen, const std::string &text) {
    std::string typed;
    gorc_input_text(text.c_str());
    waitEvent(
        screen,
        [&](XEvent &event) {
            if (event.type != KeyPress) return false;
            char buffer[32];
            KeySym symbol = NoSymbol;
            const int length = XLookupString(&event.xkey, buffer, sizeof(buffer), &symbol, nullptr);
            typed.append(buffer, static_cast<size_t>(std::max(0, length)));
            return typed.size() >= text.size();
        },
        2000);
    return typed == text || fail("按键输入的文字不对：" + typed);
}

/** 一个普通程序的剪贴板行为：自己复制过 content，按 Shift+Insert 时取当前的内容。 */
class Clipboard {
public:
    Clipboard(Stage &screen, std::string content) : display_(XOpenDisplay(DisplayString(screen.display()))), content_(std::move(content)) {
        window_ = XCreateSimpleWindow(display_, DefaultRootWindow(display_), -10, -10, 1, 1, 0, 0, 0);
        clipboard_ = XInternAtom(display_, "CLIPBOARD", False);
        utf8_ = XInternAtom(display_, "UTF8_STRING", False);
        result_ = XInternAtom(display_, "GORC_TEST", False);
        XSetSelectionOwner(display_, clipboard_, window_, CurrentTime);
        XSync(display_, False);
    }
    ~Clipboard() { XCloseDisplay(display_); }

    /** 取剪贴板里 type 类型的内容；取不到为 "<无>"。等待期间照样回答别人来取自己的内容。 */
    std::string read(const char *type = "UTF8_STRING") {
        XConvertSelection(display_, clipboard_, XInternAtom(display_, type, False), result_, window_, CurrentTime);
        std::string text = "<无>";
        serve([&](XEvent &event) {
            if (event.type != SelectionNotify) return false;
            if (event.xselection.property == None) return true;
            Atom actual = None;
            int format = 0;
            unsigned long count = 0;
            unsigned long remaining = 0;
            unsigned char *data = nullptr;
            XGetWindowProperty(display_, window_, result_, 0, 65536, True, AnyPropertyType, &actual, &format, &count, &remaining, &data);
            text.assign(reinterpret_cast<const char *>(data), count);
            XFree(data);
            return true;
        }, 1000);
        return text;
    }

    bool serve(const std::function<bool(XEvent &)> &until, int timeoutMs) {
        return eventually(
            [&] {
                while (XPending(display_) > 0) {
                    XEvent event;
                    XNextEvent(display_, &event);
                    if (event.type == SelectionRequest) answer(event.xselectionrequest);
                    if (until(event)) return true;
                }
                return false;
            },
            timeoutMs);
    }

private:
    void answer(const XSelectionRequestEvent &request) {
        XEvent reply{};
        reply.xselection = {SelectionNotify, 0,        False, display_, request.requestor, request.selection, request.target, request.property,
                            request.time};
        if (request.target == utf8_) {
            XChangeProperty(display_, request.requestor, request.property, utf8_, 8, PropModeReplace,
                            reinterpret_cast<const unsigned char *>(content_.data()), static_cast<int>(content_.size()));
        } else {
            reply.xselection.property = None;
        }
        XSendEvent(display_, request.requestor, False, NoEventMask, &reply);
        XFlush(display_);
    }

    Display *display_;
    std::string content_;
    Window window_ = None;
    Atom clipboard_ = None;
    Atom utf8_ = None;
    Atom result_ = None;
};

bool testPaste(Stage &screen, Clipboard &clipboard, const std::string &text) {
    std::atomic<bool> done{false};
    std::thread typist([&] {
        gorc_input_text(text.c_str());
        done.store(true);
    });
    std::string pasted;
    std::string marked;
    const bool pressed = eventually(
        [&] {
            clipboard.serve([](XEvent &) { return false; }, 0);
            return waitEvent(screen, [](XEvent &event) {
                return event.type == KeyPress && XLookupKeysym(&event.xkey, 0) == XK_Insert && (event.xkey.state & ShiftMask) != 0;
            }, 0);
        },
        2000);
    if (pressed) {
        marked = clipboard.read("application/x-gorc-typed");
        pasted = clipboard.read();
    }
    typist.join();
    if (!pressed) return fail("没有收到 Shift+Insert");
    if (pasted != text) return fail("粘贴的文字不对：" + pasted);
    if (marked == "<无>") return fail("临时内容没有标记");
    const std::string restored = clipboard.read();
    if (restored != "原来的内容") return fail("剪贴板没有还原：" + restored);
    if (clipboard.read("application/x-gorc-typed") != "<无>") return fail("还原后不应有标记");
    return true;
}

bool testInput(Stage &screen) {
    if (gorc_input_permission(0) != 1) return fail("X11 应当直接可以注入");
    // 归一化坐标 → 图案中央。
    const int x = 200 * 65535 / (kScreenWidth - 1);
    const int y = 200 * 65535 / (kScreenHeight - 1);
    if (gorc_input_pointer(x, y, 0) != GORC_OK) return fail("移动指针");
    Window root = None;
    Window child = None;
    int rootX = 0;
    int rootY = 0;
    int windowX = 0;
    int windowY = 0;
    unsigned mask = 0;
    XSync(screen.display(), False);
    if (!eventually(
            [&] {
                XQueryPointer(screen.display(), screen.root(), &root, &child, &rootX, &rootY, &windowX, &windowY, &mask);
                return std::abs(rootX - 200) <= 1 && std::abs(rootY - 200) <= 1;
            },
            1000)) {
        return fail("指针在 (" + std::to_string(rootX) + ", " + std::to_string(rootY) + ")，应在 (200, 200)");
    }
    // 协议的位序是左、右、中、后退、前进；X11 的按钮号是 1、3、2、8、9。
    const unsigned buttons[] = {1, 3, 2, 8, 9};
    for (int index = 0; index < 5; ++index) {
        gorc_input_pointer(x, y, 1 << index);
        gorc_input_pointer(x, y, 0);
        for (const int type : {ButtonPress, ButtonRelease}) {
            if (!waitEvent(screen, [&](XEvent &event) { return event.type == type && event.xbutton.button == buttons[index]; }, 1000)) {
                return fail("没有收到按钮 " + std::to_string(buttons[index]));
            }
        }
    }
    // 两次半格合成一格；向上为 4，向右为 7。
    gorc_input_wheel(0, 60);
    gorc_input_wheel(0, 60);
    if (!waitEvent(screen, [](XEvent &event) { return event.type == ButtonPress && event.xbutton.button == 4; }, 1000)) return fail("向上滚动");
    gorc_input_wheel(120, 0);
    if (!waitEvent(screen, [](XEvent &event) { return event.type == ButtonPress && event.xbutton.button == 7; }, 1000)) return fail("向右滚动");

    const auto keyEvent = [&](int type, KeySym symbol) {
        return waitEvent(
            screen,
            [&](XEvent &event) {
                if (event.type != type) return false;
                char text[32];
                KeySym actual = NoSymbol;
                XLookupString(&event.xkey, text, sizeof(text), &actual, nullptr);
                return actual == symbol;
            },
            1000);
    };
    // Shift + A 得到大写；方向键、右 Ctrl、小键盘等按物理键位走。
    gorc_input_key(0xE1, 1, 0x02);
    gorc_input_key(0x04, 1, 0x02);
    if (!keyEvent(KeyPress, XK_A)) return fail("Shift+A");
    gorc_input_key(0x04, 0, 0x02);
    gorc_input_key(0xE1, 0, 0);
    if (!keyEvent(KeyRelease, XK_Shift_L)) return fail("松开 Shift");
    const std::pair<int, KeySym> keys[] = {{0x28, XK_Return}, {0x29, XK_Escape}, {0x2A, XK_BackSpace}, {0x2B, XK_Tab}, {0x3A, XK_F1}, {0x45, XK_F12},
                                           {0x4C, XK_Delete}, {0x4F, XK_Right},  {0x50, XK_Left},      {0x51, XK_Down}, {0x52, XK_Up}, {0xE4, XK_Control_R},
                                           {0xE3, XK_Super_L}, {0x1E, XK_1},     {0x27, XK_0},         {0x38, XK_slash}};
    for (const auto &[usage, symbol] : keys) {
        gorc_input_key(usage, 1, 0);
        const bool pressed = keyEvent(KeyPress, symbol);
        gorc_input_key(usage, 0, 0);
        if (!pressed || !keyEvent(KeyRelease, symbol)) return fail("按键 0x" + std::to_string(usage));
    }
    // 按住不放：主控端重复发来的按下不再注入，只有系统自己的重复。
    gorc_input_key(0x05, 1, 0);
    if (!keyEvent(KeyPress, XK_b)) return fail("按住 B");
    // 会话结束时还按着的键与按钮全部松开。
    gorc_input_pointer(x, y, 1);
    gorc_input_reset();
    if (!waitEvent(screen, [](XEvent &event) { return event.type == ButtonRelease && event.xbutton.button == 1; }, 1000) &&
        !keyEvent(KeyRelease, XK_b)) {
        return fail("复位后没有松开");
    }
    char held[32];
    XQueryKeymap(screen.display(), held);
    if (std::any_of(std::begin(held), std::end(held), [](char bits) { return bits != 0; })) return fail("复位后还有键按着");

    // 键盘布局里有的字符按键输入，大写与符号带 Shift。
    if (!testTyping(screen, "Ubuntu 24.04, {Hi}!")) return false;
    // 有一个打不出来的就整段粘贴；用户原来复制的文本要还在，标记只在临时内容上有。
    Clipboard clipboard(screen, "原来的内容");
    if (!testPaste(screen, clipboard, "你好，Ubuntu！é€😀")) return false;
    if (!testPaste(screen, clipboard, "第二次")) return false;
    gorc_input_reset();
    std::printf("输入：指针、5 个按钮、滚轮、按键、按键输入的文字与粘贴的文字都正确\n");
    return true;
}

}  // namespace

int main() {
    const char *name = std::getenv("GORC_TEST_DISPLAY");
    if (name == nullptr || *name == '\0') {
        std::printf("没有设置 GORC_TEST_DISPLAY，跳过\n");
        return kSkipped;
    }
    // 引擎按这两个变量决定用 X11 还是系统门户、连哪个服务器。
    setenv("DISPLAY", name, 1);
    setenv("XDG_SESSION_TYPE", "x11", 1);
    unsetenv("WAYLAND_DISPLAY");
    if (std::getenv("GORC_TEST_VERBOSE") != nullptr) gorc_set_log_callback(onLog, nullptr, GORC_LOG_INFO);
    XInitThreads();
    Display *display = XOpenDisplay(name);
    if (display == nullptr) {
        std::fprintf(stderr, "连不上 %s\n", name);
        return 1;
    }
    if (DisplayWidth(display, DefaultScreen(display)) != kScreenWidth || DisplayHeight(display, DefaultScreen(display)) != kScreenHeight) {
        std::fprintf(stderr, "屏幕应为 %d×%d\n", kScreenWidth, kScreenHeight);
        return 1;
    }
    bool passed = false;
    {
        Stage screen(display);
        Side controller;
        Side controlled;
        passed = connect(controller, controlled) ? testVideo(screen, controller, controlled) && testCursorInVideo(screen, controlled) &&
                                                       testDisplays(screen, controlled)
                                                 : fail("建立连接");
        gorc_peer_destroy(controller.peer);
        gorc_peer_destroy(controlled.peer);
        passed = passed && testInput(screen);
    }
    XCloseDisplay(display);
    if (passed) std::printf("通过\n");
    return passed ? 0 : 1;
}
