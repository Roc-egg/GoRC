// X11 会话的屏幕采集（ADR-036）：MIT-SHM 取显示器所在的区域，XDamage 告知哪里变了，画面静止时不取也不编码。
//
// 取下来的共享内存直接包成 GstBuffer 交给编码管线，不再复制；用完自动还回来。
#include <X11/Xutil.h>
#include <X11/extensions/XShm.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xfixes.h>
#include <X11/extensions/Xrandr.h>
#include <poll.h>
#include <sys/ipc.h>
#include <sys/shm.h>

#include <algorithm>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "platform/linux/screen_capture.hpp"
#include "platform/linux/x11_common.hpp"
#include "util/log.hpp"

namespace gorc::linux_desktop {
namespace {

constexpr const char *kTag = "video";
/** 编码管线里最多同时有几帧在途，再多就丢，所以这么多张够用。 */
constexpr size_t kPoolSize = 6;

/** 一块共享内存与对应的 XImage。 */
struct SharedImage {
    XImage *image = nullptr;
    std::unique_ptr<XShmSegmentInfo> segment;  // XImage 里存着它的地址，不能随 vector 搬动
    bool busy = false;
};

/** 图像池：缓冲可能在采集已经换了显示器、甚至关掉之后才还回来，所以由缓冲共同持有。 */
struct ImagePool {
    x11::Connection display;
    std::mutex mutex;
    std::vector<SharedImage> images;

    ~ImagePool() {
        for (SharedImage &entry : images) {
            XShmDetach(display.get(), entry.segment.get());
            XDestroyImage(entry.image);
            shmdt(entry.segment->shmaddr);
        }
    }

    static std::shared_ptr<ImagePool> create(int width, int height) {
        auto pool = std::make_shared<ImagePool>();
        pool->display = x11::connect();
        if (!pool->display || XShmQueryExtension(pool->display.get()) == False) return nullptr;
        Display *display = pool->display.get();
        const int screen = DefaultScreen(display);
        for (size_t i = 0; i < kPoolSize; ++i) {
            SharedImage entry;
            entry.segment = std::make_unique<XShmSegmentInfo>();
            XShmSegmentInfo &segment = *entry.segment;
            entry.image = XShmCreateImage(display, DefaultVisual(display, screen), static_cast<unsigned>(DefaultDepth(display, screen)),
                                          ZPixmap, nullptr, &segment, static_cast<unsigned>(width), static_cast<unsigned>(height));
            if (entry.image == nullptr) return nullptr;
            const size_t size = static_cast<size_t>(entry.image->bytes_per_line) * static_cast<size_t>(height);
            segment.shmid = shmget(IPC_PRIVATE, size, IPC_CREAT | 0600);
            void *address = segment.shmid < 0 ? reinterpret_cast<void *>(-1) : shmat(segment.shmid, nullptr, 0);
            if (address == reinterpret_cast<void *>(-1)) {
                if (segment.shmid >= 0) shmctl(segment.shmid, IPC_RMID, nullptr);
                XDestroyImage(entry.image);
                return nullptr;
            }
            segment.shmaddr = static_cast<char *>(address);
            entry.image->data = segment.shmaddr;
            segment.readOnly = False;
            const Status attached = XShmAttach(display, &segment);
            XSync(display, False);
            // 两边都附着之后立即标记删除：进程被杀时系统也会回收，不会泄漏共享内存。
            shmctl(segment.shmid, IPC_RMID, nullptr);
            if (attached == 0) {
                shmdt(segment.shmaddr);
                entry.image->data = nullptr;
                XDestroyImage(entry.image);
                return nullptr;
            }
            pool->images.push_back(std::move(entry));
        }
        return pool;
    }
};

struct Lease {
    std::shared_ptr<ImagePool> pool;
    size_t index;
};

void giveBack(gpointer data) {
    std::unique_ptr<Lease> lease(static_cast<Lease *>(data));
    std::lock_guard<std::mutex> lock(lease->pool->mutex);
    lease->pool->images[lease->index].busy = false;
}

class X11Capture final : public ScreenCapture {
public:
    ~X11Capture() override { closeDamage(); }

    int open(int64_t displayId, bool showCursor) override {
        if (!display_) display_ = x11::connect();
        if (!display_) return GORC_ERR_NOT_SUPPORTED;
        x11::Monitor monitor;
        if (!x11::findMonitor(display_.get(), displayId, monitor)) return GORC_ERR_NOT_FOUND;
        const XVisualInfo visual = visualInfo();
        if (visual.red_mask != 0xFF0000 || visual.blue_mask != 0xFF) {
            log::warn(kTag, "不支持这个 X11 屏幕的像素格式（深度 " + std::to_string(visual.depth) + "）");
            return GORC_ERR_NOT_SUPPORTED;
        }
        auto pool = ImagePool::create(monitor.width, monitor.height);
        if (!pool || pool->images.front().image->bytes_per_line != monitor.width * 4) {
            log::warn(kTag, "X11 共享内存不可用，无法采集屏幕");
            return GORC_ERR_NOT_SUPPORTED;
        }
        pool_ = std::move(pool);
        monitor_ = monitor;
        requestedId_ = displayId;
        showCursor_ = showCursor;
        openDamage();
        changed_ = true;
        return GORC_OK;
    }

    bool waitChange(int timeoutMillis) override {
        drainEvents();
        if (!changed_ && !cursorMoved()) {
            pollfd descriptor{ConnectionNumber(display_.get()), POLLIN, 0};
            // 光标要画进画面时醒得勤一点：光标移动不产生 XDamage。
            poll(&descriptor, 1, showCursor_ ? std::min(timeoutMillis, 10) : timeoutMillis);
            drainEvents();
            cursorMoved();
        }
        if (layoutChanged_) {
            layoutChanged_ = false;
            // 改了分辨率、插拔了显示器：按同一块重新打开，不在了就改采主显示器。
            if (open(requestedId_, showCursor_) != GORC_OK) open(0, showCursor_);
        }
        return changed_;
    }

    GstBuffer *grab() override {
        size_t index = kPoolSize;
        {
            std::lock_guard<std::mutex> lock(pool_->mutex);
            for (size_t i = 0; i < pool_->images.size(); ++i) {
                if (!pool_->images[i].busy) {
                    index = i;
                    pool_->images[i].busy = true;
                    break;
                }
            }
        }
        if (index == kPoolSize) return nullptr;  // 编码器还没还回来：跳过这一次
        SharedImage &entry = pool_->images[index];
        changed_ = false;
        Display *display = pool_->display.get();
        const Bool taken = XShmGetImage(display, DefaultRootWindow(display), entry.image, monitor_.x, monitor_.y, AllPlanes);
        if (taken == False) {
            std::lock_guard<std::mutex> lock(pool_->mutex);
            entry.busy = false;
            layoutChanged_ = true;  // 多半是显示器刚变了：下一次 waitChange 重新打开
            return nullptr;
        }
        if (showCursor_) drawCursor(entry.image);
        const gsize size = static_cast<gsize>(entry.image->bytes_per_line) * static_cast<gsize>(entry.image->height);
        return gst_buffer_new_wrapped_full(GST_MEMORY_FLAG_READONLY, entry.image->data, size, 0, size, new Lease{pool_, index},
                                           giveBack);
    }

    void showCursor(bool show) override {
        if (show == showCursor_) return;
        showCursor_ = show;
        changed_ = true;
    }

    Geometry geometry() const override { return {monitor_.width, monitor_.height, monitor_.refreshRate, "BGRx"}; }

private:
    XVisualInfo visualInfo() {
        XVisualInfo wanted{};
        wanted.visualid = XVisualIDFromVisual(DefaultVisual(display_.get(), DefaultScreen(display_.get())));
        int count = 0;
        XVisualInfo *found = XGetVisualInfo(display_.get(), VisualIDMask, &wanted, &count);
        XVisualInfo result{};
        if (found != nullptr && count > 0) result = found[0];
        if (found != nullptr) XFree(found);
        return result;
    }

    void openDamage() {
        closeDamage();
        Display *display = display_.get();
        int errorBase = 0;
        if (XDamageQueryExtension(display, &damageEvent_, &errorBase)) {
            damage_ = XDamageCreate(display, DefaultRootWindow(display), XDamageReportNonEmpty);
        } else {
            log::warn(kTag, "X 服务器没有 XDamage，按目标帧率连续采集");
        }
        if (XRRQueryExtension(display, &randrEvent_, &errorBase)) {
            XRRSelectInput(display, DefaultRootWindow(display), RRScreenChangeNotifyMask | RRCrtcChangeNotifyMask);
        }
        XSync(display, False);
    }

    void closeDamage() {
        if (display_ && damage_ != None) XDamageDestroy(display_.get(), damage_);
        damage_ = None;
    }

    void drainEvents() {
        Display *display = display_.get();
        while (XPending(display) > 0) {
            XEvent event;
            XNextEvent(display, &event);
            if (damage_ != None && event.type == damageEvent_ + XDamageNotify) {
                XDamageSubtract(display, damage_, None, None);
                changed_ = true;
            } else if (randrEvent_ != 0 && (event.type == randrEvent_ + RRScreenChangeNotify || event.type == randrEvent_ + RRNotify)) {
                XRRUpdateConfiguration(&event);
                layoutChanged_ = true;
            }
        }
        if (damage_ == None) changed_ = true;
    }

    /** 光标要画进画面时，移动也算变化。 */
    bool cursorMoved() {
        if (!showCursor_) return false;
        Window root = None;
        Window child = None;
        int x = 0;
        int y = 0;
        int unusedX = 0;
        int unusedY = 0;
        unsigned mask = 0;
        XQueryPointer(display_.get(), DefaultRootWindow(display_.get()), &root, &child, &x, &y, &unusedX, &unusedY, &mask);
        if (x == cursorX_ && y == cursorY_) return false;
        cursorX_ = x;
        cursorY_ = y;
        changed_ = true;
        return true;
    }

    /** 光标是预乘 alpha 的 ARGB，逐像素叠到画面上。 */
    void drawCursor(XImage *image) {
        XFixesCursorImage *cursor = XFixesGetCursorImage(display_.get());
        if (cursor == nullptr) return;
        const int left = cursor->x - cursor->xhot - monitor_.x;
        const int top = cursor->y - cursor->yhot - monitor_.y;
        for (int row = 0; row < cursor->height; ++row) {
            const int y = top + row;
            if (y < 0 || y >= image->height) continue;
            auto *line = reinterpret_cast<uint8_t *>(image->data) + static_cast<size_t>(y) * static_cast<size_t>(image->bytes_per_line);
            for (int column = 0; column < cursor->width; ++column) {
                const int x = left + column;
                if (x < 0 || x >= image->width) continue;
                const unsigned long pixel = cursor->pixels[row * cursor->width + column];
                const unsigned alpha = (pixel >> 24) & 0xFF;
                if (alpha == 0) continue;
                uint8_t *target = line + static_cast<size_t>(x) * 4;
                for (int channel = 0; channel < 3; ++channel) {
                    const unsigned color = (pixel >> (channel * 8)) & 0xFF;
                    target[channel] = static_cast<uint8_t>(std::min(255u, color + target[channel] * (255 - alpha) / 255));
                }
            }
        }
        XFree(cursor);
    }

    x11::Connection display_;  // 事件与光标；取图用 pool_ 自己的连接
    std::shared_ptr<ImagePool> pool_;
    x11::Monitor monitor_;
    int64_t requestedId_ = 0;
    Damage damage_ = None;
    int damageEvent_ = 0;
    int randrEvent_ = 0;
    bool showCursor_ = true;
    bool changed_ = true;
    bool layoutChanged_ = false;
    int cursorX_ = -1;
    int cursorY_ = -1;
};

}  // namespace

std::unique_ptr<ScreenCapture> createX11Capture() { return std::make_unique<X11Capture>(); }

}  // namespace gorc::linux_desktop
