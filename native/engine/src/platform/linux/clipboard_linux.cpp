// Linux：X11 没有计数，让 XFixes 在 CLIPBOARD 选区换主人时通知，自己数。Wayland 会话里系统把剪贴板同步给 XWayland，同样换主人。
#include <X11/Xlib.h>
#include <X11/extensions/Xfixes.h>

#include <mutex>

#include "clipboard/clipboard.hpp"
#include "gorc/engine.h"
#include "platform/linux/x11_common.hpp"

namespace gorc::clipboard {
namespace {

class Watcher {
public:
    bool read(int64_t &out) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!display_ && !open()) return false;
        while (XPending(display_.get()) > 0) {
            XEvent event;
            XNextEvent(display_.get(), &event);
            if (event.type == fixesEvent_ + XFixesSelectionNotify) ++changes_;
        }
        out = changes_;
        return true;
    }

private:
    bool open() {
        display_ = x11::connect();
        if (!display_) return false;
        int errorBase = 0;
        if (!XFixesQueryExtension(display_.get(), &fixesEvent_, &errorBase)) {
            display_.reset();
            return false;
        }
        XFixesSelectSelectionInput(display_.get(), DefaultRootWindow(display_.get()),
                                   XInternAtom(display_.get(), "CLIPBOARD", False), XFixesSetSelectionOwnerNotifyMask);
        // 立即生效：之后的变化都不漏。
        XSync(display_.get(), False);
        return true;
    }

    std::mutex mutex_;
    x11::Connection display_;
    int fixesEvent_ = 0;
    int64_t changes_ = 0;
};

}  // namespace

bool changeCount(int64_t &out) {
    static Watcher watcher;
    return watcher.read(out);
}

int setFiles(const std::vector<std::string> &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::clipboard
