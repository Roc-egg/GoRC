// Linux 视频源（docs/02 §3.5、ADR-036）：屏幕画面或合成测试画面，都交给 GStreamer 编码（h264_encoder_gst）。
//
// 采集线程的规则与其他平台相同：只在画面变化时编码，按目标帧率限速；静止时每秒重编一次保活，收到关键帧请求时
// 立即重编，接收端随时可以起播。推流中改参数只记下新值，采集线程在下一轮应用：尺寸或帧率变化重建编码器，
// 只改码率时直接作用于编码器。
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <future>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"
#include "platform/linux/gst_common.hpp"
#include "platform/linux/h264_encoder_gst.hpp"
#include "platform/linux/portal_session.hpp"
#include "platform/linux/screen_capture.hpp"
#include "platform/linux/session_linux.hpp"
#include "platform/linux/x11_common.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video {
namespace {

using linux_desktop::Geometry;
using linux_desktop::PortalSession;
using linux_desktop::PortalStream;
using linux_desktop::ScreenCapture;

constexpr const char *kTag = "video";
constexpr double kKeepaliveInterval = 1.0;
constexpr double kKeyframeResponse = 0.05;
constexpr int kIdleWaitMillis = 50;
constexpr auto kStartTimeout = std::chrono::seconds(10);

double nowSeconds() { return static_cast<double>(clock::nowMicros()) / 1e6; }

/** 两种视频源共用的部分：参数、编码器与状态。除注明外都只在采集线程上使用。 */
class SourceBase : public EncodedVideoSource {
public:
    SourceBase(const SenderOptions &options, EncodedFrameSink sink) : options_(options), sink_(std::move(sink)) {}

    void requestKeyframe() override { keyframeRequested_.store(true); }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(sharedMutex_);
        pending_ = options;
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(sharedMutex_);
        return state_;
    }

    int start() {
        auto ready = std::make_shared<std::promise<int>>();
        std::future<int> result = ready->get_future();
        thread_ = std::thread([this, ready] { run(*ready); });
        if (result.wait_for(kStartTimeout) != std::future_status::ready) {
            log::warn(kTag, "启动视频源超时");
            stop();
            return GORC_ERR_TIMEOUT;
        }
        const int code = result.get();
        if (code != GORC_OK) stop();
        return code;
    }

    void stop() override {
        stopped_.store(true);
        if (thread_.joinable()) thread_.join();
    }

protected:
    virtual void run(std::promise<int> &ready) = 0;

    /** 取出待应用的参数；返回是否改了。 */
    bool takePending() {
        std::optional<SenderOptions> next;
        {
            std::lock_guard<std::mutex> lock(sharedMutex_);
            next.swap(pending_);
        }
        if (!next) return false;
        const int source = options_.source;
        options_ = *next;
        options_.source = source;
        return true;
    }

    /** 按画面尺寸与当前参数准备好编码器；尺寸、帧率、像素格式变了或出错时重建。 */
    bool prepareEncoder(const Geometry &source) {
        gst::EncoderFormat wanted;
        wanted.sourceWidth = source.width;
        wanted.sourceHeight = source.height;
        wanted.pixelFormat = source.pixelFormat;
        wanted.fps = options_.fps;
        wanted.bitrateKbps = options_.bitrateKbps;
        fitSize(source.width, source.height, options_.maxLongSide, wanted.width, wanted.height);
        if (encoder_ && !encoder_->failed()) {
            const gst::EncoderFormat &current = encoder_->format();
            const bool same = current.sourceWidth == wanted.sourceWidth && current.sourceHeight == wanted.sourceHeight &&
                              std::strcmp(current.pixelFormat, wanted.pixelFormat) == 0 && current.width == wanted.width &&
                              current.height == wanted.height && current.fps == wanted.fps;
            if (same && (current.bitrateKbps == wanted.bitrateKbps || encoder_->setBitrate(wanted.bitrateKbps))) return true;
        }
        encoder_.reset();  // 先停旧的：同一块显卡的编码会话数有限
        encoder_ = gst::H264EncoderGst::create(wanted, sink_);
        publish(source);
        return encoder_ != nullptr;
    }

    void encode(GstBuffer *buffer, const Geometry &source) {
        if (!prepareEncoder(source)) {
            gst_buffer_unref(buffer);
            return;
        }
        const double now = nowSeconds();
        encoder_->encode(buffer, now, keyframeRequested_.exchange(false));
        lastEncode_ = now;
    }

    void publish(const Geometry &source) {
        std::lock_guard<std::mutex> lock(sharedMutex_);
        state_.sourceWidth = source.width;
        state_.sourceHeight = source.height;
        state_.refreshRate = source.refreshRate > 0 ? source.refreshRate : kDefaultRefreshRate;
        if (encoder_) {
            state_.width = encoder_->format().width;
            state_.height = encoder_->format().height;
        } else {
            fitSize(source.width, source.height, options_.maxLongSide, state_.width, state_.height);
        }
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
        state_.encoder = encoder_ ? gst::describeCodec(encoder_->name()) : CodecInfo{};
    }

    SenderOptions options_;
    EncodedFrameSink sink_;
    std::unique_ptr<gst::H264EncoderGst> encoder_;
    double lastEncode_ = 0;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
    std::mutex sharedMutex_;
    std::optional<SenderOptions> pending_;  // sharedMutex_ 保护
    SenderState state_;                     // sharedMutex_ 保护
    std::thread thread_;
};

// ---- 屏幕 ----------------------------------------------------------------------------------------

class ScreenSource final : public SourceBase {
public:
    using SourceBase::SourceBase;
    ~ScreenSource() override { stop(); }

    int selectDisplay(int64_t displayId) override {
        if (!displayExists(displayId)) return GORC_ERR_NOT_FOUND;
        if (stopped_.load()) return GORC_ERR_INVALID_STATE;
        requestedDisplay_.store(displayId);
        return GORC_OK;
    }

protected:
    void run(std::promise<int> &ready) override {
        capture_ = linux_desktop::isWayland() ? linux_desktop::createPortalCapture() : linux_desktop::createX11Capture();
        const int opened = capture_->open(0, options_.showCursor);
        if (opened == GORC_OK) {
            publish(capture_->geometry());
            const Geometry geometry = capture_->geometry();
            log::info(kTag, "屏幕采集已开始（主显示器 " + std::to_string(geometry.width) + "×" + std::to_string(geometry.height) +
                                "，" + (linux_desktop::isWayland() ? "PipeWire" : "X11") + "）");
        }
        ready.set_value(opened);
        if (opened != GORC_OK) return;
        gst::Buffer last;  // 静止时重编用；像素不复制，只共享
        bool dirty = true;
        while (!stopped_.load()) {
            const int64_t display = requestedDisplay_.exchange(kNoDisplayRequest);
            if (display != kNoDisplayRequest) {
                if (capture_->open(display, options_.showCursor) != GORC_OK) {
                    log::warn(kTag, "切换显示器失败，改回主显示器");
                    capture_->open(0, options_.showCursor);
                }
                last.reset();
                dirty = true;
                keyframeRequested_.store(true);
            }
            if (takePending()) {
                capture_->showCursor(options_.showCursor);
                // 码率可以直接改；尺寸、帧率变了要立即按新参数重编当前画面。
                if (encoder_ && last) {
                    const std::string before = signature();
                    prepareEncoder(capture_->geometry());
                    if (signature() != before) keyframeRequested_.store(true);
                }
                publish(capture_->geometry());
            }
            const double interval = 1.0 / std::max(1, options_.fps);
            const double sinceEncode = nowSeconds() - lastEncode_;
            if (dirty) {
                // 已知有变化：等到下一个帧时刻再取，取到的就是最新的画面。
                const double wait = interval - sinceEncode;
                if (wait > 0.0005) std::this_thread::sleep_for(std::chrono::duration<double>(std::min(wait, 0.05)));
                if (nowSeconds() - lastEncode_ < interval - 0.0005) continue;
                if (GstBuffer *buffer = capture_->grab()) {
                    dirty = false;
                    remember(last, buffer);
                    encode(buffer, capture_->geometry());
                } else {
                    // 编码器还没还回缓冲，或显示器刚变了：后者要经 waitChange 重新打开才取得到。
                    std::this_thread::sleep_for(std::chrono::milliseconds(2));
                    capture_->waitChange(1);
                }
                continue;
            }
            const bool keyframe = keyframeRequested_.load() && sinceEncode > kKeyframeResponse;
            if (keyframe || sinceEncode >= kKeepaliveInterval) {
                // 保活时重新取一次：个别显卡驱动直接写屏幕时不报告变化，这样最多晚一秒。
                GstBuffer *buffer = capture_->grab();
                if (buffer != nullptr) remember(last, buffer);
                else if (last) buffer = gst_buffer_copy(last.get());
                if (buffer != nullptr) encode(buffer, capture_->geometry());
                else lastEncode_ = nowSeconds();
                continue;
            }
            const double untilKeepalive = (kKeepaliveInterval - sinceEncode) * 1000;
            dirty = capture_->waitChange(std::clamp(static_cast<int>(untilKeepalive), 1, kIdleWaitMillis));
        }
        encoder_.reset();
        last.reset();
        capture_.reset();
        log::info(kTag, "屏幕采集已停止");
    }

private:
    static constexpr int64_t kNoDisplayRequest = -1;

    static void remember(gst::Buffer &last, GstBuffer *buffer) { last.reset(gst_buffer_copy(buffer)); }

    std::string signature() const {
        if (!encoder_) return {};
        const gst::EncoderFormat &format = encoder_->format();
        return std::to_string(format.width) + "x" + std::to_string(format.height) + "@" + std::to_string(format.fps);
    }

    std::unique_ptr<ScreenCapture> capture_;
    std::atomic<int64_t> requestedDisplay_{kNoDisplayRequest};
};

// ---- 合成测试画面 --------------------------------------------------------------------------------

/** 与其他平台相同的画面：亮度是随帧移动的斜条纹，色度固定；噪点源的上面四分之一是随机噪点。 */
class TestPatternSource final : public SourceBase {
public:
    using SourceBase::SourceBase;
    ~TestPatternSource() override { stop(); }

    // 合成画面不随显示器变化；只检查显示器存在，会话层的切换流程在测试里照样走得通。
    int selectDisplay(int64_t displayId) override { return displayExists(displayId) ? GORC_OK : GORC_ERR_NOT_FOUND; }

protected:
    void run(std::promise<int> &ready) override {
        const Geometry pattern{kTestPatternWidth, kTestPatternHeight, kDefaultRefreshRate, "I420"};
        // 直接按编码尺寸画，不经过缩放。
        const bool started = prepareEncoder(sized(pattern));
        ready.set_value(started ? GORC_OK : GORC_ERR_NOT_SUPPORTED);
        if (!started) return;
        log::info(kTag, "合成测试画面已开始");
        double next = nowSeconds();
        while (!stopped_.load()) {
            takePending();
            const Geometry geometry = sized(pattern);
            encode(draw(geometry.width, geometry.height), geometry);
            next = std::max(next + 1.0 / std::max(1, options_.fps), nowSeconds());
            std::this_thread::sleep_for(std::chrono::duration<double>(std::max(0.0, next - nowSeconds())));
            publishPattern();
        }
        encoder_.reset();
    }

private:
    Geometry sized(const Geometry &pattern) const {
        Geometry result = pattern;
        fitSize(pattern.width, pattern.height, options_.maxLongSide, result.width, result.height);
        return result;
    }

    /** 对外报告的“显示器”仍是 1920×1080。 */
    void publishPattern() {
        std::lock_guard<std::mutex> lock(sharedMutex_);
        state_.sourceWidth = kTestPatternWidth;
        state_.sourceHeight = kTestPatternHeight;
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
    }

    GstBuffer *draw(int width, int height) {
        const auto lumaWidth = static_cast<size_t>(width);
        // GStreamer 的 I420 每行按 4 字节对齐。
        const size_t lumaStride = (lumaWidth + 3) & ~size_t{3};
        const size_t chromaStride = ((lumaWidth + 1) / 2 + 3) & ~size_t{3};
        const size_t chromaHeight = static_cast<size_t>((height + 1) / 2);
        const size_t size = lumaStride * static_cast<size_t>(height) + chromaStride * chromaHeight * 2;
        GstBuffer *buffer = gst_buffer_new_allocate(nullptr, size, nullptr);
        GstMapInfo map;
        gst_buffer_map(buffer, &map, GST_MAP_WRITE);
        for (int y = 0; y < height; ++y) {
            uint8_t *row = map.data + static_cast<size_t>(y) * lumaStride;
            if (options_.source == GORC_VIDEO_SOURCE_TEST_NOISE && y < height / 4) {
                fillNoise(row, lumaWidth);
                continue;
            }
            for (int x = 0; x < width; ++x) {
                row[x] = static_cast<uint8_t>(16 + ((x + y + static_cast<int>(frameIndex_ * 4)) / 8 % 2) * 200);
            }
        }
        std::memset(map.data + lumaStride * static_cast<size_t>(height), 128, chromaStride * chromaHeight * 2);
        gst_buffer_unmap(buffer, &map);
        ++frameIndex_;
        return buffer;
    }

    /** xorshift64：每帧都不同的噪点，帧间预测无从下手，编码器只能用满码率。 */
    void fillNoise(uint8_t *row, size_t size) {
        for (size_t x = 0; x < size; x += sizeof(noise_)) {
            noise_ ^= noise_ << 13;
            noise_ ^= noise_ >> 7;
            noise_ ^= noise_ << 17;
            std::memcpy(row + x, &noise_, std::min(sizeof(noise_), size - x));
        }
    }

    uint64_t frameIndex_ = 0;
    uint64_t noise_ = 0x9E3779B97F4A7C15;
};

template <typename Source>
int startSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    auto source = std::make_unique<Source>(options, std::move(sink));
    const int result = source->start();
    if (result == GORC_OK) out = std::move(source);
    return result;
}

}  // namespace

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    if (!gst::ready()) return GORC_ERR_NOT_SUPPORTED;
    if (options.source == GORC_VIDEO_SOURCE_SCREEN) return startSource<ScreenSource>(options, std::move(sink), out);
    return startSource<TestPatternSource>(options, std::move(sink), out);
}

int screenCapturePermission(bool request) {
    if (linux_desktop::isWayland()) {
        PortalSession &portal = PortalSession::instance();
        if (portal.active()) return 1;
        if (request) portal.request();
        return 0;
    }
    // X11 不需要授权；没有 X 服务器（只有命令行）时不能被控。
    return x11::connect() ? 1 : GORC_ERR_NOT_SUPPORTED;
}

int stopScreenCapture() {
    if (linux_desktop::isWayland()) PortalSession::instance().close();
    return GORC_OK;
}

int listDisplays(std::vector<DisplayInfo> &out) {
    if (linux_desktop::isWayland()) {
        // 只列用户允许共享的那几块；还没有允许时为空，允许后会话层会再取一次。
        const std::vector<PortalStream> streams = PortalSession::instance().streams();
        for (const PortalStream &stream : streams) {
            DisplayInfo info;
            info.id = stream.id;
            info.x = stream.x;
            info.y = stream.y;
            info.width = stream.width;
            info.height = stream.height;
            info.refreshRate = kDefaultRefreshRate;
            info.primary = &stream == &streams.front();
            out.push_back(std::move(info));
        }
        return GORC_OK;
    }
    const x11::Connection display = x11::connect();
    if (!display) return GORC_ERR_NOT_SUPPORTED;
    for (const x11::Monitor &monitor : x11::monitors(display.get())) {
        DisplayInfo info;
        info.id = monitor.id;
        info.x = monitor.x;
        info.y = monitor.y;
        info.width = monitor.width;
        info.height = monitor.height;
        info.refreshRate = monitor.refreshRate;
        info.primary = monitor.primary;
        info.name = monitor.name;
        out.push_back(std::move(info));
    }
    return GORC_OK;
}

}  // namespace gorc::video
