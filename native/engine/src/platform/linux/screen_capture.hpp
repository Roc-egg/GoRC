// 屏幕画面的来源（ADR-036）：X11 直接取，Wayland 经系统门户取 PipeWire 流。都只在视频源的采集线程上使用。
#pragma once

#include <gst/gst.h>

#include <cstdint>
#include <memory>

namespace gorc::linux_desktop {

struct Geometry {
    int width = 0;  // 像素
    int height = 0;
    int refreshRate = 0;  // 0 为未知
    /** GStreamer 的像素格式名；32 位、不含透明度。 */
    const char *pixelFormat = "BGRx";
};

class ScreenCapture {
public:
    virtual ~ScreenCapture() = default;

    /** 改为采集 displayId（0 为主显示器）；不存在返回 GORC_ERR_NOT_FOUND，没有授权返回 GORC_ERR_PERMISSION_DENIED。 */
    virtual int open(int64_t displayId, bool showCursor) = 0;

    /** 等画面变化，最多 timeoutMillis；有变化返回 true。 */
    virtual bool waitChange(int timeoutMillis) = 0;

    /** 取现在的画面；所有权交给调用方，暂时取不到返回 nullptr。取完后 geometry() 与它一致。 */
    virtual GstBuffer *grab() = 0;

    /** 光标画进画面与否；做不到时（Wayland 由系统画）忽略。 */
    virtual void showCursor(bool show) = 0;

    virtual Geometry geometry() const = 0;
};

std::unique_ptr<ScreenCapture> createX11Capture();
std::unique_ptr<ScreenCapture> createPortalCapture();

}  // namespace gorc::linux_desktop
