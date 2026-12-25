// Wayland 会话的屏幕采集（ADR-036）：门户给的 PipeWire 流经 pipewiresrc 取出。只有画面变化时系统才送来新的一帧。
#include <gst/app/gstappsink.h>
#include <gst/video/video.h>
#include <unistd.h>

#include <condition_variable>
#include <mutex>
#include <string>

#include "gorc/engine.h"
#include "platform/linux/gst_common.hpp"
#include "platform/linux/portal_session.hpp"
#include "platform/linux/screen_capture.hpp"
#include "util/log.hpp"

namespace gorc::linux_desktop {
namespace {

constexpr const char *kTag = "video";
/** 打开后等第一帧的时间：系统会立即送来一帧完整画面。 */
constexpr int kFirstFrameMillis = 3000;

class PortalCapture final : public ScreenCapture {
public:
    ~PortalCapture() override { stop(); }

    int open(int64_t displayId, bool) override {
        PortalSession &session = PortalSession::instance();
        const std::vector<PortalStream> streams = session.streams();
        if (!session.active() || streams.empty()) return GORC_ERR_PERMISSION_DENIED;
        const PortalStream *target = nullptr;
        for (const PortalStream &stream : streams) {
            if (displayId == 0 ? target == nullptr : stream.id == displayId) target = &stream;
        }
        if (target == nullptr) return GORC_ERR_NOT_FOUND;
        if (!gst::available("pipewiresrc")) {
            log::warn(kTag, "缺少 gstreamer1.0-pipewire，无法采集屏幕");
            return GORC_ERR_NOT_SUPPORTED;
        }
        const int descriptor = session.openPipeWire();
        if (descriptor < 0) return GORC_ERR_UNAVAILABLE;
        stop();
        // always-copy：不把系统的缓冲占着，否则编码慢一点桌面合成就会停住等我们还。
        // 只要系统内存里的 32 位格式：显存缓冲（DMABUF）的导入因驱动而异。
        const std::string description = "pipewiresrc name=source fd=" + std::to_string(descriptor) + " path=" + std::to_string(target->node) +
                                        " do-timestamp=true always-copy=true ! video/x-raw,format={BGRx,BGRA,RGBx,RGBA}"
                                        " ! appsink name=output max-buffers=1 drop=true sync=false async=false emit-signals=true";
        GError *error = nullptr;
        gst::Pipeline pipeline(gst_parse_launch(description.c_str(), &error));
        if (!pipeline || error != nullptr) {
            log::warn(kTag, std::string("建不起屏幕采集：") + (error != nullptr ? error->message : "未知原因"));
            g_clear_error(&error);
            ::close(descriptor);
            return GORC_ERR_INTERNAL;
        }
        descriptor_ = descriptor;
        node_ = target->node;
        GstElement *output = gst_bin_get_by_name(GST_BIN(pipeline.get()), "output");
        g_signal_connect(output, "new-sample", G_CALLBACK(onSample), this);
        gst_object_unref(output);
        bus_.reset(gst_element_get_bus(pipeline.get()));
        if (gst_element_set_state(pipeline.get(), GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
            log::warn(kTag, "屏幕采集启动失败：" + gst::takeError(bus_.get()));
            return GORC_ERR_INTERNAL;
        }
        pipeline_ = std::move(pipeline);
        std::unique_lock<std::mutex> lock(mutex_);
        if (!arrived_.wait_for(lock, std::chrono::milliseconds(kFirstFrameMillis), [this] { return latest_ != nullptr; })) {
            log::warn(kTag, "系统没有送来屏幕画面：" + gst::takeError(bus_.get()));
            return GORC_ERR_TIMEOUT;
        }
        adoptGeometry();
        return GORC_OK;
    }

    bool waitChange(int timeoutMillis) override {
        std::unique_lock<std::mutex> lock(mutex_);
        arrived_.wait_for(lock, std::chrono::milliseconds(timeoutMillis), [this] { return fresh_; });
        return fresh_;
    }

    GstBuffer *grab() override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!latest_) return nullptr;
        fresh_ = false;
        adoptGeometry();
        // 同一帧可能要重编（保活、关键帧），时间戳由编码器写在副本上；像素不复制。
        return gst_buffer_copy(gst_sample_get_buffer(latest_.get()));
    }

    void showCursor(bool) override {}  // 光标由系统画在画面里，去不掉

    Geometry geometry() const override { return geometry_; }

private:
    static GstFlowReturn onSample(GstElement *sink, gpointer data) {
        auto *self = static_cast<PortalCapture *>(data);
        gst::Sample sample(gst_app_sink_pull_sample(GST_APP_SINK(sink)));
        if (!sample) return GST_FLOW_OK;
        GstBuffer *buffer = gst_sample_get_buffer(sample.get());
        // 只移动了光标等情况下会送来没有画面的空缓冲。
        if (buffer == nullptr || gst_buffer_get_size(buffer) == 0) return GST_FLOW_OK;
        {
            std::lock_guard<std::mutex> lock(self->mutex_);
            self->latest_ = std::move(sample);
            self->fresh_ = true;
        }
        self->arrived_.notify_one();
        return GST_FLOW_OK;
    }

    /** 调用方持有 mutex_。 */
    void adoptGeometry() {
        GstVideoInfo info;
        if (!gst_video_info_from_caps(&info, gst_sample_get_caps(latest_.get()))) return;
        if (geometry_.width != GST_VIDEO_INFO_WIDTH(&info) || geometry_.height != GST_VIDEO_INFO_HEIGHT(&info) || node_ != reportedNode_) {
            PortalSession::instance().setFrameSize(node_, GST_VIDEO_INFO_WIDTH(&info), GST_VIDEO_INFO_HEIGHT(&info));
            reportedNode_ = node_;
        }
        geometry_.width = GST_VIDEO_INFO_WIDTH(&info);
        geometry_.height = GST_VIDEO_INFO_HEIGHT(&info);
        geometry_.pixelFormat = gst_video_format_to_string(GST_VIDEO_INFO_FORMAT(&info));
    }

    void stop() {
        pipeline_.reset();
        // pipewiresrc 用的是它自己复制的一份，这个要由我们关。
        if (descriptor_ >= 0) ::close(descriptor_);
        descriptor_ = -1;
        std::lock_guard<std::mutex> lock(mutex_);
        latest_.reset();
        fresh_ = false;
    }

    int descriptor_ = -1;
    uint32_t node_ = 0;
    uint32_t reportedNode_ = 0;
    gst::Bus bus_;
    gst::Pipeline pipeline_;
    std::mutex mutex_;
    std::condition_variable arrived_;
    gst::Sample latest_;
    bool fresh_ = false;
    Geometry geometry_;
};

}  // namespace

std::unique_ptr<ScreenCapture> createPortalCapture() { return std::make_unique<PortalCapture>(); }

}  // namespace gorc::linux_desktop
