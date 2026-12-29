// Linux 视频接收（docs/04 §6、§8，ADR-036）：组好的 Annex-B 帧 → GStreamer 解码 → 画进 AWT 重量级 Canvas 的 X11 窗口。
//
// 解码与呈现是两条管线：换渲染目标（离开、回到会话页）只重建后一条，解码不受影响，而且能立即把最后一帧画上去，
// 画面静止时也不用等新的一帧。没有渲染目标时只解码。
// 从关键帧起播：等待关键帧期间与解码失败时丢帧并请求关键帧（间隔 ≥ 300 ms），不显示花屏。
#include <X11/Xlib.h>
#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/video/video.h>
#include <gst/video/videooverlay.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <iterator>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"
#include "platform/linux/gst_common.hpp"
#include "platform/linux/x11_common.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video {
namespace {

constexpr const char *kTag = "video";
constexpr int64_t kKeyframeRequestIntervalMicros = 300'000;
/** 没有新帧时也定期醒来：窗口改了大小而画面静止时要重画。 */
constexpr auto kIdleWake = std::chrono::milliseconds(100);
/** 接收队列上限：解码长时间跟不上时清空，从下一个关键帧继续，不让延迟无限累积。 */
constexpr size_t kMaxQueuedFrames = 60;

/** 硬件优先；软件解码按片并行（按帧并行每个线程要多压一帧，延迟成倍增加）。 */
struct DecoderChoice {
    const char *element;
    const char *options;
};
const DecoderChoice kDecoders[] = {
    {"vah264dec", ""},
    {"nvh264dec", ""},
    {"avdec_h264", " thread-type=slice output-corrupt=false"},
    {"openh264dec", ""},
};

/** 把解码后的画面画进一个 X11 窗口。 */
class Presenter {
public:
    static std::unique_ptr<Presenter> create(Window window, GstCaps *caps) {
        std::unique_ptr<Presenter> presenter(new Presenter(window));
        for (const bool accelerated : {true, false}) {
            if (presenter->start(caps, accelerated)) return presenter;
        }
        log::warn(kTag, "画面显示不出来：请安装 gstreamer1.0-gl 或 gstreamer1.0-x");
        return nullptr;
    }

    bool accepts(GstCaps *caps) const { return gst_caps_is_equal(caps, caps_.get()); }

    void show(GstBuffer *buffer) { gst_app_src_push_buffer(GST_APP_SRC(source_), gst_buffer_copy(buffer)); }

    /** 显卡管线中途出错时返回 true，由调用方重建（会改用软件呈现）。 */
    bool failed() {
        const std::string reason = gst::takeError(bus_.get());
        if (reason.empty()) return false;
        log::warn(kTag, "画面呈现出错：" + reason);
        if (accelerated_) glUnusable = true;
        return true;
    }

    /** 窗口大小变了就重画；返回是否要再送一次当前帧。 */
    bool followResize() {
        int width = 0;
        int height = 0;
        if (!windowSize(width, height) || (width == width_ && height == height_)) return false;
        width_ = width;
        height_ = height;
        // ximagesink 只在 expose 时重新读窗口大小，否则一直按旧的居中。
        gst_video_overlay_expose(GST_VIDEO_OVERLAY(overlay_));
        if (!accelerated_) applySize();
        return true;
    }

private:
    explicit Presenter(Window window) : window_(window), display_(x11::connect()) {}

    bool start(GstCaps *caps, bool accelerated) {
        if (accelerated && (glUnusable || !gst::available("glimagesink"))) return false;
        if (!accelerated && !gst::available("ximagesink")) return false;
        // 不按时间戳等待（sync=false）：来一帧画一帧。显卡负责缩放与颜色转换；软件呈现时由 videoscale 缩到窗口大小并补黑边。
        const std::string description =
            std::string("appsrc name=source is-live=true format=time block=false max-buffers=2 leaky-type=downstream ! ") +
            (accelerated ? "glimagesink name=sink sync=false force-aspect-ratio=true handle-events=false qos=false"
                         : "videoscale add-borders=true n-threads=2 ! videoconvert n-threads=2 ! capsfilter name=size !"
                           " ximagesink name=sink sync=false handle-events=false qos=false");
        GError *error = nullptr;
        gst::Pipeline pipeline(gst_parse_launch(description.c_str(), &error));
        if (!pipeline || error != nullptr) {
            g_clear_error(&error);
            return false;
        }
        const auto borrow = [&](const char *name) {
            GstElement *element = gst_bin_get_by_name(GST_BIN(pipeline.get()), name);
            if (element != nullptr) gst_object_unref(element);
            return element;
        };
        source_ = borrow("source");
        size_ = borrow("size");
        GstElement *sink = borrow("sink");
        overlay_ = sink;
        accelerated_ = accelerated;
        gst_app_src_set_caps(GST_APP_SRC(source_), caps);
        gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(sink), window_);
        windowSize(width_, height_);
        if (!accelerated) applySize();
        bus_.reset(gst_element_get_bus(pipeline.get()));
        if (gst_element_set_state(pipeline.get(), GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
            log::info(kTag, std::string(accelerated ? "glimagesink" : "ximagesink") + " 启动失败：" + gst::takeError(bus_.get()));
            if (accelerated) glUnusable = true;
            return false;
        }
        pipeline_ = std::move(pipeline);
        caps_.reset(gst_caps_ref(caps));
        log::info(kTag, accelerated ? "画面呈现：OpenGL" : "画面呈现：软件缩放");
        return true;
    }

    bool windowSize(int &width, int &height) {
        if (!display_) return false;
        Window root = None;
        int x = 0;
        int y = 0;
        unsigned w = 0;
        unsigned h = 0;
        unsigned border = 0;
        unsigned depth = 0;
        if (XGetGeometry(display_.get(), window_, &root, &x, &y, &w, &h, &border, &depth) == 0) return false;
        width = static_cast<int>(w);
        height = static_cast<int>(h);
        return true;
    }

    void applySize() {
        if (size_ == nullptr) return;
        const gst::Caps caps(gst_caps_new_simple("video/x-raw", "width", G_TYPE_INT, std::max(2, width_), "height", G_TYPE_INT,
                                                 std::max(2, height_), "pixel-aspect-ratio", GST_TYPE_FRACTION, 1, 1, nullptr));
        g_object_set(size_, "caps", caps.get(), nullptr);
    }

    static std::atomic<bool> glUnusable;

    Window window_;
    x11::Connection display_;
    gst::Bus bus_;
    gst::Pipeline pipeline_;
    gst::Caps caps_;
    GstElement *source_ = nullptr;
    GstElement *size_ = nullptr;
    GstElement *overlay_ = nullptr;
    bool accelerated_ = false;
    int width_ = 0;
    int height_ = 0;
};

std::atomic<bool> Presenter::glUnusable{false};

class LinuxVideoRenderer final : public VideoRenderer {
public:
    LinuxVideoRenderer(std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters, void *target)
        : requestKeyframe_(std::move(requestKeyframe)), counters_(std::move(counters)), target_(toWindow(target)) {}

    ~LinuxVideoRenderer() override { stop(); }

    int start() {
        if (!createDecoder()) return GORC_ERR_NOT_SUPPORTED;
        thread_ = std::thread([this] { run(); });
        return GORC_OK;
    }

    void submit(std::vector<std::byte> &&frame, int64_t captureMicros) override {
        if (stopped_.load()) return;
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            if (queue_.size() >= kMaxQueuedFrames) {
                queue_.clear();
                overflowed_ = true;
            }
            queue_.push_back({std::move(frame), captureMicros});
        }
        queueSignal_.notify_one();
    }

    // 同步完成：返回后不再碰旧窗口，AWT 随后就会销毁它。
    void setRenderTarget(void *target) override {
        if (stopped_.load()) return;
        std::lock_guard<std::mutex> lock(presentMutex_);
        const Window window = toWindow(target);
        if (window == target_) return;
        presenter_.reset();
        target_ = window;
        present();
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        queueSignal_.notify_all();
        if (thread_.joinable()) {
            // 极端情况下最后一个引用在解码线程里释放（关键帧回调持有的会话随之析构）：不能自己等自己。
            if (thread_.get_id() == std::this_thread::get_id()) thread_.detach();
            else thread_.join();
        }
        decoder_.reset();
        std::lock_guard<std::mutex> lock(presentMutex_);
        presenter_.reset();
        last_.reset();
    }

private:
    struct QueuedFrame {
        std::vector<std::byte> data;
        int64_t captureMicros;
    };

    static Window toWindow(void *target) { return static_cast<Window>(reinterpret_cast<uintptr_t>(target)); }

    void run() {
        std::deque<QueuedFrame> batch;
        while (!stopped_.load()) {
            bool overflowed = false;
            {
                std::unique_lock<std::mutex> lock(queueMutex_);
                queueSignal_.wait_for(lock, kIdleWake, [this] { return stopped_.load() || !queue_.empty(); });
                if (stopped_.load()) break;
                batch.swap(queue_);
                overflowed = overflowed_;
                overflowed_ = false;
            }
            if (overflowed) {
                log::warn(kTag, "解码积压过多，清空队列并等待关键帧");
                restartDecoder();
                drop();
            }
            for (QueuedFrame &frame : batch) {
                if (stopped_.load()) break;
                decode(std::move(frame));
            }
            batch.clear();
            const std::string reason = gst::takeError(bus_.get());
            if (!reason.empty()) {
                log::warn(kTag, "解码失败，等待关键帧：" + reason);
                // 硬件解码器建得起来但解不了这个流：以后不再用它。
                if (std::strcmp(kDecoders[decoderIndex_].element, "avdec_h264") != 0) unusable_[decoderIndex_] = true;
                restartDecoder();
                drop();
            }
            std::lock_guard<std::mutex> lock(presentMutex_);
            if (presenter_ && presenter_->failed()) {
                presenter_.reset();
                present();
            } else if (presenter_ && presenter_->followResize()) {
                present();
            }
        }
    }

    bool createDecoder() {
        if (!gst::ready()) return false;
        for (size_t i = 0; i < std::size(kDecoders); ++i) {
            if (unusable_[i] || !gst::available(kDecoders[i].element)) continue;
            const std::string description =
                "appsrc name=source is-live=true format=time block=false"
                " caps=video/x-h264,stream-format=byte-stream,alignment=au ! h264parse ! " +
                std::string(kDecoders[i].element) + " name=decoder" + kDecoders[i].options +
                " ! video/x-raw ! appsink name=output sync=false async=false max-buffers=0 emit-signals=true qos=false";
            GError *error = nullptr;
            gst::Pipeline pipeline(gst_parse_launch(description.c_str(), &error));
            if (!pipeline || error != nullptr) {
                g_clear_error(&error);
                continue;
            }
            GstElement *output = gst_bin_get_by_name(GST_BIN(pipeline.get()), "output");
            g_signal_connect(output, "new-sample", G_CALLBACK(onSample), this);
            gst_object_unref(output);
            source_ = gst_bin_get_by_name(GST_BIN(pipeline.get()), "source");
            gst_object_unref(source_);
            bus_.reset(gst_element_get_bus(pipeline.get()));
            if (gst_element_set_state(pipeline.get(), GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
                unusable_[i] = true;
                continue;
            }
            decoder_ = std::move(pipeline);
            if (i != decoderIndex_ || !announced_) log::info(kTag, std::string("H.264 解码器：") + kDecoders[i].element);
            decoderIndex_ = i;
            announced_ = true;
            counters_->setDecoder(gst::describeCodec(kDecoders[i].element));
            return true;
        }
        log::warn(kTag, "没有能用的 H.264 解码器：请安装 gstreamer1.0-libav");
        return false;
    }

    void restartDecoder() {
        waitingForKeyframe_ = true;
        decoder_.reset();
        createDecoder();
    }

    void decode(QueuedFrame &&frame) {
        const auto *data = reinterpret_cast<const uint8_t *>(frame.data.data());
        bool hasIdr = false;
        bool hasSlice = false;
        for (const NalUnit &nal : splitAnnexB(data, frame.data.size())) {
            if (nal.type() == kNalIdr) hasIdr = true;
            if (nal.type() == kNalSlice || nal.type() == kNalIdr) hasSlice = true;
        }
        if (!decoder_ || !hasSlice || (waitingForKeyframe_ && !hasIdr)) return drop();
        if (hasIdr) waitingForKeyframe_ = false;
        // 时间戳只用来把输出对回这一帧的采集时刻；不参与呈现。
        const GstClockTime tag = ++frameTag_ * GST_MSECOND;
        {
            std::lock_guard<std::mutex> lock(tagMutex_);
            tags_.push_back({tag, frame.captureMicros});
            if (tags_.size() > kMaxQueuedFrames * 2) tags_.pop_front();
        }
        auto *bytes = new std::vector<std::byte>(std::move(frame.data));
        GstBuffer *buffer = gst_buffer_new_wrapped_full(GST_MEMORY_FLAG_READONLY, bytes->data(), bytes->size(), 0, bytes->size(), bytes,
                                                        [](gpointer held) { delete static_cast<std::vector<std::byte> *>(held); });
        GST_BUFFER_PTS(buffer) = tag;
        GST_BUFFER_DTS(buffer) = tag;
        if (!hasIdr) GST_BUFFER_FLAG_SET(buffer, GST_BUFFER_FLAG_DELTA_UNIT);
        gst_app_src_push_buffer(GST_APP_SRC(source_), buffer);
    }

    static GstFlowReturn onSample(GstElement *sink, gpointer data) {
        gst::Sample sample(gst_app_sink_pull_sample(GST_APP_SINK(sink)));
        if (sample) static_cast<LinuxVideoRenderer *>(data)->onDecoded(std::move(sample));
        return GST_FLOW_OK;
    }

    void onDecoded(gst::Sample sample) {
        GstVideoInfo info;
        if (!gst_video_info_from_caps(&info, gst_sample_get_caps(sample.get()))) return;
        counters_->framesDecoded.fetch_add(1, std::memory_order_relaxed);
        counters_->width.store(GST_VIDEO_INFO_WIDTH(&info));
        counters_->height.store(GST_VIDEO_INFO_HEIGHT(&info));
        const int64_t captured = takeTag(GST_BUFFER_PTS(gst_sample_get_buffer(sample.get())));
        {
            std::lock_guard<std::mutex> lock(presentMutex_);
            last_ = std::move(sample);
            present();
        }
        counters_->latency.record(captured);
    }

    int64_t takeTag(GstClockTime tag) {
        std::lock_guard<std::mutex> lock(tagMutex_);
        while (!tags_.empty()) {
            const auto [candidate, captured] = tags_.front();
            if (candidate > tag) break;
            tags_.pop_front();
            if (candidate == tag) return captured;
        }
        return kNoCaptureTime;
    }

    /** 调用方持有 presentMutex_：把最后一帧交给显示。 */
    void present() {
        if (target_ == None || !last_ || stopped_.load()) return;
        GstCaps *caps = gst_sample_get_caps(last_.get());
        if (!presenter_ || !presenter_->accepts(caps)) {
            presenter_.reset();
            presenter_ = Presenter::create(target_, caps);
        }
        if (presenter_) presenter_->show(gst_sample_get_buffer(last_.get()));
    }

    void drop() {
        counters_->framesDropped.fetch_add(1, std::memory_order_relaxed);
        waitingForKeyframe_ = true;
        const int64_t now = clock::nowMicros();
        if (now - lastKeyframeRequest_ < kKeyframeRequestIntervalMicros) return;
        lastKeyframeRequest_ = now;
        requestKeyframe_();
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::thread thread_;
    std::atomic<bool> stopped_{false};

    std::mutex queueMutex_;
    std::condition_variable queueSignal_;
    std::deque<QueuedFrame> queue_;  // queueMutex_ 保护
    bool overflowed_ = false;        // queueMutex_ 保护

    // 以下只在解码线程上用（start 除外）。
    gst::Bus bus_;
    gst::Pipeline decoder_;
    GstElement *source_ = nullptr;
    size_t decoderIndex_ = 0;
    bool unusable_[std::size(kDecoders)] = {};
    bool announced_ = false;
    bool waitingForKeyframe_ = true;
    int64_t lastKeyframeRequest_ = 0;
    uint64_t frameTag_ = 0;

    std::mutex tagMutex_;
    std::deque<std::pair<GstClockTime, int64_t>> tags_;  // tagMutex_ 保护

    std::mutex presentMutex_;
    Window target_ = None;                  // presentMutex_ 保护
    std::unique_ptr<Presenter> presenter_;  // presentMutex_ 保护
    gst::Sample last_;                      // presentMutex_ 保护
};

}  // namespace

int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters,
                       std::unique_ptr<VideoRenderer> &out) {
    auto renderer = std::make_unique<LinuxVideoRenderer>(std::move(requestKeyframe), std::move(counters), renderTarget);
    const int result = renderer->start();
    if (result == GORC_OK) out = std::move(renderer);
    return result;
}

}  // namespace gorc::video
