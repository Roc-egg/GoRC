// Android 视频接收（docs/04 §6、§8 的 Android 一栏，B8 主控端）：组好的 Annex-B 帧 → AMediaCodec 硬件解码 → 直接输出到
// 画面组件的 Surface（ANativeWindow），帧不经过 Java。
//
// - 解码在专用线程上进行，网络线程只入队；不设抖动缓冲，解出就 releaseOutputBuffer(render=true)，由系统合成显示。
// - 从关键帧起播：解码器按关键帧前的 SPS 建立（宽高取自 SPS，csd-0/csd-1 为 SPS/PPS），等待关键帧期间的帧丢弃并请求
//   关键帧（PLI，间隔 ≥ 300 ms）。SPS 变了（对端换了尺寸）就重建解码器。
// - 低延迟：low-latency=1（Android 11 起的标准键）与高通的厂商键，没有的解码器忽略。
// - 渲染目标（ANativeWindow）更换：两者都有窗口时用 setOutputSurface 直接切换；从无到有或从有到无要重建解码器
//   （MediaCodec 不能在“输出到缓冲区”和“输出到 Surface”之间切换），之后等下一个关键帧。更换是同步的：返回时解码器
//   已不再往旧窗口输出，画面组件在 surfaceDestroyed 里摘下目标后 Surface 就可以销毁。
// - 延迟统计：送入时的 presentationTimeUs 用递增序号，输出时据此对上采集时刻（docs/04 §11）。
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "gorc/engine.h"
#include "platform/android/codec_info_android.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/h264_sps.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::android {
namespace {

constexpr const char *kTag = "video";
constexpr const char *kMime = "video/avc";
constexpr int64_t kKeyframeRequestIntervalMicros = 300000;
/** 积压上限：超过说明解码跟不上，清空后从下一个关键帧重新开始。 */
constexpr size_t kMaxQueuedFrames = 60;
/** 解码器里还有没输出的帧时，隔这么久取一次输出。 */
constexpr auto kDrainInterval = std::chrono::milliseconds(4);
constexpr auto kIdleWake = std::chrono::milliseconds(500);
/** 等输入缓冲的时限：解码器满了说明输出没被取走，先取输出再试。 */
constexpr int64_t kInputTimeoutMicros = 10000;
constexpr size_t kMaxPendingTags = 32;

/** ANativeWindow 引用（acquire / release 配对）。 */
class WindowRef {
public:
    WindowRef() = default;
    explicit WindowRef(ANativeWindow *window) : window_(window) {
        if (window_ != nullptr) ANativeWindow_acquire(window_);
    }
    WindowRef(const WindowRef &other) : WindowRef(other.window_) {}
    WindowRef &operator=(const WindowRef &other) {
        if (this != &other) {
            WindowRef copy(other);
            std::swap(window_, copy.window_);
        }
        return *this;
    }
    ~WindowRef() {
        if (window_ != nullptr) ANativeWindow_release(window_);
    }
    ANativeWindow *get() const { return window_; }

private:
    ANativeWindow *window_ = nullptr;
};

struct QueuedFrame {
    std::vector<std::byte> data;
    int64_t captureMicros;
};

}  // namespace

class AndroidVideoRenderer final : public VideoRenderer {
public:
    AndroidVideoRenderer(void *target, std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters)
        : requestKeyframe_(std::move(requestKeyframe)),
          counters_(std::move(counters)),
          pendingWindow_(static_cast<ANativeWindow *>(target)) {
        thread_ = std::thread([this] { run(); });
    }

    ~AndroidVideoRenderer() override { stop(); }

    void submit(std::vector<std::byte> &&frame, int64_t captureMicros) override {
        if (stopped_.load()) return;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (queue_.size() >= kMaxQueuedFrames) {
                queue_.clear();
                overflowed_ = true;
            }
            queue_.push_back(QueuedFrame{std::move(frame), captureMicros});
        }
        signal_.notify_one();
    }

    void setRenderTarget(void *target) override {
        if (stopped_.load()) return;
        std::unique_lock<std::mutex> lock(mutex_);
        pendingWindow_ = WindowRef(static_cast<ANativeWindow *>(target));
        windowChanged_ = true;
        const uint64_t request = ++windowRequests_;
        signal_.notify_one();
        // 解码线程最多在等输入缓冲（10 ms）时晚一点看到；给足余量，超时也不会出错，只是旧窗口多用一会儿。
        applied_.wait_for(lock, std::chrono::seconds(1), [&] { return stopped_.load() || windowApplied_ >= request; });
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        signal_.notify_all();
        applied_.notify_all();
        if (!thread_.joinable()) return;
        if (thread_.get_id() == std::this_thread::get_id()) {
            thread_.detach();
        } else {
            thread_.join();
        }
    }

private:
    void run() {
        std::deque<QueuedFrame> batch;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            window_ = pendingWindow_;
        }
        for (;;) {
            bool windowChanged = false;
            bool overflowed = false;
            uint64_t windowRequest = 0;
            WindowRef nextWindow;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                const auto wait = tags_.empty() ? kIdleWake : kDrainInterval;
                signal_.wait_for(lock, wait, [this] { return stopped_.load() || !queue_.empty() || windowChanged_; });
                if (stopped_.load()) break;
                batch.swap(queue_);
                windowChanged = windowChanged_;
                windowChanged_ = false;
                if (windowChanged) {
                    nextWindow = pendingWindow_;
                    windowRequest = windowRequests_;
                }
                overflowed = overflowed_;
                overflowed_ = false;
            }
            if (windowChanged) {
                const bool restarted = switchWindow(nextWindow);
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    windowApplied_ = windowRequest;
                }
                applied_.notify_all();
                // 关键帧请求会进入传输层的锁，调用方可能正持着它等这次切换：先放行调用方再请求。
                if (restarted) drop();
            }
            if (overflowed) {
                log::warn(kTag, "解码积压过多，清空队列并等待关键帧");
                releaseCodec();
                drop();
            }
            // 积压时每帧都要解码（P 帧依赖前一帧），系统只显示最新的。
            for (auto &frame : batch) {
                if (stopped_.load()) break;
                decode(frame);
            }
            batch.clear();
            drain();
        }
        releaseCodec();
    }

    void requestKeyframeThrottled() {
        const int64_t now = clock::nowMicros();
        if (now - lastKeyframeRequest_ < kKeyframeRequestIntervalMicros) return;
        lastKeyframeRequest_ = now;
        requestKeyframe_();
    }

    void drop() {
        counters_->framesDropped.fetch_add(1, std::memory_order_relaxed);
        waitingForKeyframe_ = true;
        requestKeyframeThrottled();
    }

    /** 换渲染目标：两边都有窗口时直接切换输出；否则关掉解码器（下一个关键帧时重建），返回 true 表示要请求关键帧。 */
    bool switchWindow(const WindowRef &next) {
        if (next.get() == window_.get()) return false;
        const bool bothSurfaces = codec_ != nullptr && window_.get() != nullptr && next.get() != nullptr;
        window_ = next;
        if (bothSurfaces && AMediaCodec_setOutputSurface(codec_, window_.get()) == AMEDIA_OK) return false;
        releaseCodec();
        return true;
    }

    void decode(const QueuedFrame &frame) {
        const auto *data = reinterpret_cast<const uint8_t *>(frame.data.data());
        const auto nals = splitAnnexB(data, frame.data.size());
        const NalUnit *sps = nullptr;
        const NalUnit *pps = nullptr;
        bool hasIdr = false;
        bool hasSlice = false;
        for (const NalUnit &nal : nals) {
            switch (nal.type()) {
                case kNalSps:
                    sps = &nal;
                    break;
                case kNalPps:
                    pps = &nal;
                    break;
                case kNalIdr:
                    hasIdr = true;
                    hasSlice = true;
                    break;
                case kNalSlice:
                    hasSlice = true;
                    break;
                default:
                    break;
            }
        }
        if (!hasSlice) return;
        if (sps != nullptr && pps != nullptr && !ensureCodec(*sps, *pps)) return drop();
        if (codec_ == nullptr || (waitingForKeyframe_ && !hasIdr)) return drop();
        if (!queueInput(data, frame.data.size(), frame.captureMicros)) {
            // 解码器满了：取走输出后再试一次，还不行就丢掉这一帧并从关键帧重来。
            drain();
            if (!queueInput(data, frame.data.size(), frame.captureMicros)) return drop();
        }
        if (hasIdr) waitingForKeyframe_ = false;
        drain();
    }

    /** SPS/PPS 与当前解码器的相同时沿用，否则按新的参数集重建。 */
    bool ensureCodec(const NalUnit &sps, const NalUnit &pps) {
        std::vector<uint8_t> newSps(sps.data, sps.data + sps.size);
        std::vector<uint8_t> newPps(pps.data, pps.data + pps.size);
        if (codec_ != nullptr && newSps == sps_ && newPps == pps_) return true;
        releaseCodec();
        int width = 0;
        int height = 0;
        if (!parseSpsSize(sps.data, sps.size, width, height)) {
            log::warn(kTag, "无法解析 SPS");
            return false;
        }
        AMediaCodec *codec = AMediaCodec_createDecoderByType(kMime);
        if (codec == nullptr) {
            log::warn(kTag, "找不到 H.264 解码器（MediaCodec）");
            return false;
        }
        AMediaFormat *format = AMediaFormat_new();
        AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, kMime);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, width);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, height);
        const std::vector<uint8_t> csd0 = withStartCode(newSps);
        const std::vector<uint8_t> csd1 = withStartCode(newPps);
        AMediaFormat_setBuffer(format, "csd-0", csd0.data(), csd0.size());
        AMediaFormat_setBuffer(format, "csd-1", csd1.data(), csd1.size());
        // 实时解码：不为平滑播放攒帧（docs/04 §5 的解码器一栏）。不认识的键解码器会忽略。
        AMediaFormat_setInt32(format, "low-latency", 1);
        AMediaFormat_setInt32(format, "priority", 0);
        AMediaFormat_setInt32(format, "vendor.qti-ext-dec-low-latency.enable", 1);
        media_status_t status = AMediaCodec_configure(codec, format, window_.get(), nullptr, 0);
        AMediaFormat_delete(format);
        if (status == AMEDIA_OK) status = AMediaCodec_start(codec);
        if (status != AMEDIA_OK) {
            log::warn(kTag, "H.264 解码器启动失败（" + std::to_string(static_cast<int>(status)) + "）");
            AMediaCodec_delete(codec);
            return false;
        }
        codec_ = codec;
        sps_ = std::move(newSps);
        pps_ = std::move(newPps);
        counters_->width.store(width);
        counters_->height.store(height);
        const CodecInfo info = platform::describeCodec(codec);
        counters_->setDecoder(info);
        log::info(kTag, "H.264 解码器已创建（" + info.name + "，" + std::to_string(width) + "×" + std::to_string(height) +
                            (window_.get() != nullptr ? "，输出到 Surface）" : "，只解码）"));
        return true;
    }

    static std::vector<uint8_t> withStartCode(const std::vector<uint8_t> &nal) {
        std::vector<uint8_t> out{0, 0, 0, 1};
        out.insert(out.end(), nal.begin(), nal.end());
        return out;
    }

    bool queueInput(const uint8_t *data, size_t size, int64_t captureMicros) {
        const ssize_t index = AMediaCodec_dequeueInputBuffer(codec_, kInputTimeoutMicros);
        if (index < 0) return false;
        size_t capacity = 0;
        uint8_t *buffer = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(index), &capacity);
        if (buffer == nullptr || capacity < size) {
            // 帧比解码器的输入缓冲还大（极端码率）：交还空缓冲，丢掉这一帧。
            AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(index), 0, 0, 0, 0);
            return false;
        }
        std::memcpy(buffer, data, size);
        const uint64_t pts = ++nextPts_;
        if (AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(index), 0, size, pts, 0) != AMEDIA_OK) return false;
        tags_.emplace_back(pts, captureMicros);
        while (tags_.size() > kMaxPendingTags) tags_.pop_front();
        return true;
    }

    /** 取走全部已解出的帧：有窗口时送去显示，记下解码帧数、尺寸与延迟。 */
    void drain() {
        if (codec_ == nullptr) return;
        for (int round = 0; round < 64; ++round) {
            AMediaCodecBufferInfo info{};
            const ssize_t index = AMediaCodec_dequeueOutputBuffer(codec_, &info, 0);
            if (index >= 0) {
                const bool render = window_.get() != nullptr && info.size >= 0;
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(index), render);
                if ((info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                counters_->framesDecoded.fetch_add(1, std::memory_order_relaxed);
                counters_->latency.record(takeTag(static_cast<uint64_t>(info.presentationTimeUs)));
            } else if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                updateOutputSize();
            } else if (index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                continue;
            } else {
                break;  // TRY_AGAIN_LATER 或错误
            }
        }
    }

    int64_t takeTag(uint64_t pts) {
        while (!tags_.empty() && tags_.front().first < pts) tags_.pop_front();
        if (tags_.empty() || tags_.front().first != pts) return kNoCaptureTime;
        const int64_t capture = tags_.front().second;
        tags_.pop_front();
        return capture;
    }

    void updateOutputSize() {
        AMediaFormat *format = AMediaCodec_getOutputFormat(codec_);
        if (format == nullptr) return;
        int32_t width = 0;
        int32_t height = 0;
        int32_t left = 0;
        int32_t top = 0;
        int32_t right = 0;
        int32_t bottom = 0;
        AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_WIDTH, &width);
        AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_HEIGHT, &height);
        // 解码器按宏块对齐输出（如 1920×1088），有效区域看裁剪框。
        if (AMediaFormat_getInt32(format, "crop-left", &left) && AMediaFormat_getInt32(format, "crop-right", &right) &&
            AMediaFormat_getInt32(format, "crop-top", &top) && AMediaFormat_getInt32(format, "crop-bottom", &bottom)) {
            width = right - left + 1;
            height = bottom - top + 1;
        }
        AMediaFormat_delete(format);
        if (width > 0 && height > 0) {
            counters_->width.store(width);
            counters_->height.store(height);
        }
    }

    void releaseCodec() {
        if (codec_ == nullptr) return;
        AMediaCodec_stop(codec_);
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        sps_.clear();
        pps_.clear();
        tags_.clear();
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::thread thread_;
    std::atomic<bool> stopped_{false};

    // 入队与渲染目标：网络线程、调用方线程与解码线程共用，持 mutex_ 访问。
    std::mutex mutex_;
    std::condition_variable signal_;
    std::deque<QueuedFrame> queue_;
    bool overflowed_ = false;
    WindowRef pendingWindow_;
    bool windowChanged_ = false;
    std::condition_variable applied_;
    uint64_t windowRequests_ = 0;
    uint64_t windowApplied_ = 0;

    // 以下只在解码线程上访问（tags_ 在 wait 的谓词外读取大小，只用来决定等待时长）。
    WindowRef window_;
    AMediaCodec *codec_ = nullptr;
    std::vector<uint8_t> sps_;
    std::vector<uint8_t> pps_;
    std::deque<std::pair<uint64_t, int64_t>> tags_;
    uint64_t nextPts_ = 0;
    bool waitingForKeyframe_ = true;
    int64_t lastKeyframeRequest_ = 0;
};

}  // namespace gorc::video::android

namespace gorc::video {

int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe,
                       std::shared_ptr<ReceiverCounters> counters, std::unique_ptr<VideoRenderer> &out) {
    out = std::make_unique<android::AndroidVideoRenderer>(renderTarget, std::move(requestKeyframe), std::move(counters));
    return GORC_OK;
}

}  // namespace gorc::video
