// X11 光标（docs/04 §7 光标分离）：位置用 XQueryPointer，形状用 XFixes（预乘 ARGB）。形状只在系统报告变化时才取。
// Wayland 不让应用知道光标在哪，由系统把它画进画面，这里返回不支持，主控端就不另外绘制（ADR-036）。
#include <X11/extensions/Xfixes.h>

#include <algorithm>
#include <mutex>
#include <vector>

#include "cursor/cursor.hpp"
#include "platform/linux/session_linux.hpp"
#include "platform/linux/x11_common.hpp"
#include "util/clock.hpp"

namespace gorc::cursor {
namespace {

class CursorReader {
public:
    int state(int64_t displayId, gorc_cursor_state &out) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!display_ && !open()) return GORC_ERR_NOT_SUPPORTED;
        Display *display = display_.get();
        const int64_t now = nowMillis();
        // 显示器的位置很少变，每秒查一次。
        if (displayId != displayId_ || now - checkedAt_ > 1000) {
            if (!x11::findMonitor(display, displayId, monitor_)) return GORC_ERR_NOT_FOUND;
            displayId_ = displayId;
            checkedAt_ = now;
        }
        while (XPending(display) > 0) {
            XEvent event;
            XNextEvent(display, &event);
            if (event.type == fixesEvent_ + XFixesCursorNotify) shapeChanged_ = true;
        }
        if (shapeChanged_) readShape();
        Window root = None;
        Window child = None;
        int x = 0;
        int y = 0;
        int unusedX = 0;
        int unusedY = 0;
        unsigned mask = 0;
        if (!XQueryPointer(display, DefaultRootWindow(display), &root, &child, &x, &y, &unusedX, &unusedY, &mask)) {
            return GORC_ERR_NOT_FOUND;
        }
        const int left = x - monitor_.x;
        const int top = y - monitor_.y;
        const bool inside = left >= 0 && top >= 0 && left < monitor_.width && top < monitor_.height;
        out.visible = inside && !blank_ ? 1 : 0;
        out.x = normalize(left, monitor_.width);
        out.y = normalize(top, monitor_.height);
        out.shape_id = shape_;
        return GORC_OK;
    }

private:
    static int64_t nowMillis() { return gorc::clock::nowMicros() / 1000; }

    bool open() {
        display_ = x11::connect();
        if (!display_) return false;
        int errorBase = 0;
        if (!XFixesQueryExtension(display_.get(), &fixesEvent_, &errorBase)) {
            display_.reset();
            return false;
        }
        XFixesSelectCursorInput(display_.get(), DefaultRootWindow(display_.get()), XFixesDisplayCursorNotifyMask);
        return true;
    }

    void readShape() {
        XFixesCursorImage *image = XFixesGetCursorImage(display_.get());
        if (image == nullptr) return;
        shapeChanged_ = false;
        const int width = std::min<int>(image->width, kMaxSide);
        const int height = std::min<int>(image->height, kMaxSide);
        std::vector<uint8_t> rgba(static_cast<size_t>(width) * static_cast<size_t>(height) * 4);
        bool anything = false;
        for (int row = 0; row < height; ++row) {
            for (int column = 0; column < width; ++column) {
                const unsigned long pixel = image->pixels[row * image->width + column];
                uint8_t *target = &rgba[(static_cast<size_t>(row) * static_cast<size_t>(width) + static_cast<size_t>(column)) * 4];
                target[0] = static_cast<uint8_t>(pixel >> 16);
                target[1] = static_cast<uint8_t>(pixel >> 8);
                target[2] = static_cast<uint8_t>(pixel);
                target[3] = static_cast<uint8_t>(pixel >> 24);
                if (target[3] != 0) anything = true;
            }
        }
        // 全透明的光标就是程序把它藏起来了（看视频、打字时）。
        blank_ = !anything;
        Shape shape;
        if (anything && makeShape(width, height, image->xhot, image->yhot, rgba.data(), shape)) shape_ = shapeCache().put(std::move(shape));
        XFree(image);
    }

    std::mutex mutex_;
    x11::Connection display_;
    x11::Monitor monitor_;
    int64_t displayId_ = -1;
    int64_t checkedAt_ = 0;
    int fixesEvent_ = 0;
    bool shapeChanged_ = true;
    bool blank_ = false;
    uint32_t shape_ = 0;
};

}  // namespace

int cursorState(int64_t displayId, gorc_cursor_state &out) {
    if (linux_desktop::isWayland()) return GORC_ERR_NOT_SUPPORTED;
    static auto *reader = new CursorReader();  // 不析构：进程退出时其他线程可能还在读
    return reader->state(displayId, out);
}

}  // namespace gorc::cursor
