// 剪贴板一律经 X11 操作，Wayland 会话里经 XWayland：Wayland 只让有焦点的程序写剪贴板，而桌面会把 X11 的剪贴板
// 同步给 Wayland 程序，不看焦点。
// CLIPBOARD 与 PRIMARY 都放：Shift+Insert 在多数程序里贴前者，在终端里贴后者。
//
// 原来的内容只留得住文本（图片等会丢）；放回去之后由这里继续提供，直到别的程序复制了新内容。
// 临时内容带一个标记类型，剪贴板同步（AwtClipboard）见到就不当成用户复制的内容发给对方；另带通用的“别记录”标记。
#include "platform/linux/paste_text.hpp"

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <fcntl.h>
#include <poll.h>
#include <unistd.h>

#include <algorithm>
#include <condition_variable>
#include <mutex>
#include <optional>
#include <thread>
#include <vector>

#include "platform/linux/x11_common.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::linux_desktop {
namespace {

constexpr const char *kTag = "input";
constexpr int64_t kReadOldMicros = 300'000;
/** 桌面来问过有哪些类型之后再等这么久，Wayland 程序就知道剪贴板换了。 */
constexpr int64_t kAnnounceMicros = 40'000;
constexpr int64_t kAnnounceTimeoutMicros = 300'000;
/** 文字被取走之后再等这么久才放回原来的内容：有的程序会取两次。 */
constexpr int64_t kQuietMicros = 80'000;
constexpr int64_t kPasteTimeoutMicros = 1'000'000;

class PasteBoard {
public:
    PasteBoard() {
        display_ = x11::connect();
        if (!display_ || pipe2(wake_, O_CLOEXEC | O_NONBLOCK) != 0) return;
        Display *display = display_.get();
        window_ = XCreateSimpleWindow(display, DefaultRootWindow(display), -10, -10, 1, 1, 0, 0, 0);
        XSelectInput(display, window_, PropertyChangeMask);
        const auto atom = [&](const char *name) { return XInternAtom(display, name, False); };
        clipboard_ = atom("CLIPBOARD");
        targets_ = atom("TARGETS");
        utf8_ = atom("UTF8_STRING");
        plainUtf8_ = atom("text/plain;charset=utf-8");
        plain_ = atom("text/plain");
        typed_ = atom("application/x-gorc-typed");
        secret_ = atom("x-kde-passwordManagerHint");
        property_ = atom("GORC_SELECTION");
        std::thread([this] { run(); }).detach();
        ready_ = true;
    }

    bool paste(const std::string &text, const std::function<void()> &press, bool viaWayland) {
        if (!ready_) return false;
        std::unique_lock<std::mutex> lock(mutex_);
        job_ = Job{text, press, viaWayland};
        done_ = false;
        const char byte = 0;
        [[maybe_unused]] const ssize_t written = write(wake_[1], &byte, 1);
        finished_.wait(lock, [this] { return done_; });
        return true;
    }

private:
    struct Job {
        std::string text;
        std::function<void()> press;
        bool viaWayland = false;
    };

    void run() {
        while (true) {
            // XPending 会把连接里的数据都读进队列，之后 poll 才可靠。
            pump();
            std::optional<Job> job;
            {
                std::lock_guard<std::mutex> lock(mutex_);
                job.swap(job_);
            }
            if (job) {
                perform(*job);
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    done_ = true;
                }
                finished_.notify_all();
                continue;
            }
            wait(-1);
        }
    }

    void perform(const Job &job) {
        Display *display = display_.get();
        const std::optional<std::string> old = owns_ ? std::optional<std::string>(content_) : readCurrent();
        own(job.text, true);
        if (job.viaWayland) {
            const int64_t announced = clock::nowMicros();
            waitUntil([&] { return targetsAskedAt_ > announced && clock::nowMicros() - targetsAskedAt_ > kAnnounceMicros; },
                      kAnnounceTimeoutMicros);
        }
        const int64_t pressed = clock::nowMicros();
        job.press();
        const bool taken = waitUntil(
            [&] { return textTakenAt_ > pressed && clock::nowMicros() - textTakenAt_ > kQuietMicros; }, kPasteTimeoutMicros);
        if (!taken && textTakenAt_ <= pressed) log::info(kTag, "没有程序来取要输入的文字：光标可能不在能输入的地方");
        if (old) {
            own(*old, false);
            XSetSelectionOwner(display, XA_PRIMARY, None, CurrentTime);
        } else {
            content_.clear();
            owns_ = false;
            XSetSelectionOwner(display, clipboard_, None, CurrentTime);
            XSetSelectionOwner(display, XA_PRIMARY, None, CurrentTime);
        }
        XFlush(display);
    }

    void own(const std::string &content, bool temporary) {
        Display *display = display_.get();
        content_ = content;
        temporary_ = temporary;
        XSetSelectionOwner(display, clipboard_, window_, CurrentTime);
        if (temporary) XSetSelectionOwner(display, XA_PRIMARY, window_, CurrentTime);
        owns_ = XGetSelectionOwner(display, clipboard_) == window_;
        XFlush(display);
    }

    /** 当前剪贴板里的文本；没有、不是文本或大到要分段传时为空。 */
    std::optional<std::string> readCurrent() {
        Display *display = display_.get();
        if (XGetSelectionOwner(display, clipboard_) == None) return std::nullopt;
        answered_ = false;
        XConvertSelection(display, clipboard_, utf8_, property_, window_, CurrentTime);
        XFlush(display);
        if (!waitUntil([&] { return answered_; }, kReadOldMicros) || !answer_) return std::nullopt;
        Atom type = None;
        int format = 0;
        unsigned long count = 0;
        unsigned long remaining = 0;
        unsigned char *data = nullptr;
        std::optional<std::string> result;
        if (XGetWindowProperty(display, window_, property_, 0, 256 * 1024, True, AnyPropertyType, &type, &format, &count, &remaining,
                               &data) == Success &&
            type == utf8_ && format == 8 && remaining == 0) {
            result = std::string(reinterpret_cast<const char *>(data), count);
        }
        if (data != nullptr) XFree(data);
        return result;
    }

    template <typename Predicate>
    bool waitUntil(Predicate predicate, int64_t timeoutMicros) {
        const int64_t deadline = clock::nowMicros() + timeoutMicros;
        while (true) {
            pump();
            if (predicate()) return true;
            if (clock::nowMicros() > deadline) return false;
            wait(5);
        }
    }

    void wait(int timeoutMillis) {
        pollfd descriptors[2] = {{ConnectionNumber(display_.get()), POLLIN, 0}, {wake_[0], POLLIN, 0}};
        poll(descriptors, 2, timeoutMillis);
        char drained[16];
        while (read(wake_[0], drained, sizeof(drained)) > 0) {
        }
    }

    void pump() {
        while (XPending(display_.get()) > 0) {
            XEvent event;
            XNextEvent(display_.get(), &event);
            if (event.type == SelectionRequest) {
                serve(event.xselectionrequest);
            } else if (event.type == SelectionNotify && event.xselection.selection == clipboard_) {
                answered_ = true;
                answer_ = event.xselection.property != None;
            } else if (event.type == SelectionClear && event.xselectionclear.selection == clipboard_) {
                // 自己重新声明拥有时也会收到旧的那次，以服务器此刻的回答为准。
                owns_ = XGetSelectionOwner(display_.get(), clipboard_) == window_;
                if (!owns_) content_.clear();
            }
        }
    }

    void serve(const XSelectionRequestEvent &request) {
        Display *display = display_.get();
        XEvent reply{};
        reply.xselection.type = SelectionNotify;
        reply.xselection.requestor = request.requestor;
        reply.xselection.selection = request.selection;
        reply.xselection.target = request.target;
        reply.xselection.time = request.time;
        reply.xselection.property = request.property != None ? request.property : request.target;
        const Atom property = reply.xselection.property;
        const auto put = [&](Atom type, int format, const void *data, size_t count) {
            XChangeProperty(display, request.requestor, property, type, format, PropModeReplace,
                            static_cast<const unsigned char *>(data), static_cast<int>(count));
        };
        if (request.target == targets_) {
            std::vector<Atom> offered = {targets_, utf8_, plainUtf8_, plain_, XA_STRING};
            if (temporary_) offered.insert(offered.end(), {typed_, secret_});
            put(XA_ATOM, 32, offered.data(), offered.size());
            targetsAskedAt_ = clock::nowMicros();
        } else if (request.target == utf8_ || request.target == plainUtf8_ || request.target == plain_ || request.target == XA_STRING) {
            put(request.target, 8, content_.data(), content_.size());
            textTakenAt_ = clock::nowMicros();
        } else if (temporary_ && request.target == secret_) {
            put(secret_, 8, "secret", 6);
        } else if (temporary_ && request.target == typed_) {
            put(typed_, 8, "", 0);
        } else {
            reply.xselection.property = None;
        }
        XSendEvent(display, request.requestor, False, NoEventMask, &reply);
        XFlush(display);
    }

    x11::Connection display_;
    Window window_ = None;
    int wake_[2] = {-1, -1};
    bool ready_ = false;
    Atom clipboard_ = None;
    Atom targets_ = None;
    Atom utf8_ = None;
    Atom plainUtf8_ = None;
    Atom plain_ = None;
    Atom typed_ = None;
    Atom secret_ = None;
    Atom property_ = None;

    // 以下只在工作线程上用。
    std::string content_;
    bool temporary_ = false;
    bool owns_ = false;
    bool answered_ = false;
    bool answer_ = false;
    int64_t targetsAskedAt_ = 0;
    int64_t textTakenAt_ = 0;

    std::mutex mutex_;
    std::condition_variable finished_;
    std::optional<Job> job_;  // mutex_ 保护
    bool done_ = false;       // mutex_ 保护
};

}  // namespace

bool pasteText(const std::string &text, const std::function<void()> &paste, bool viaWayland) {
    static auto *board = new PasteBoard();  // 不析构：工作线程一直在提供剪贴板内容
    return board->paste(text, paste, viaWayland);
}

}  // namespace gorc::linux_desktop
