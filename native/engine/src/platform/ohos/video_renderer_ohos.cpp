// 鸿蒙视频接收（docs/04 §5、§8 的 HarmonyOS 一栏，B8 主控端）：组好的 Annex-B 帧 → OH_VideoDecoder 硬件解码 →
// 直接输出到画面组件 XComponent 的 OHNativeWindow，帧不经过 Kotlin（ADR-003）。
//
// - 解码器用异步回调模式（API 11）：系统在回调线程上交来空闲的输入缓冲与解出的输出缓冲。输入缓冲记进队列，由解码线程
//   填帧后送回；输出缓冲在回调里立即送显示（Surface 模式）或直接释放（还没有画面组件时只解码）。
// - 从关键帧起播：解码器按关键帧前的 SPS 建立（宽高取自 SPS），等待关键帧期间的帧丢弃并请求关键帧（间隔 ≥ 300 ms）；
//   SPS 变了或解码器报错就重建。低延迟开关（API 12）不攒帧。
// - 渲染目标更换：两边都是窗口时 OH_VideoDecoder_SetSurface 直接切换；从无到有或从有到无要重建解码器，之后等关键帧。
//   更换是同步的：返回时已不再往旧窗口输出，画面组件销毁 Surface 前摘下目标即可。
// - 延迟统计：送入时的 pts 用递增序号，输出时据此对上采集时刻（docs/04 §11）。
#include <multimedia/player_framework/native_avbuffer.h>
#include <multimedia/player_framework/native_avcodec_base.h>
#include <multimedia/player_framework/native_avcodec_videodecoder.h>
#include <multimedia/player_framework/native_avformat.h>
#include <native_window/external_window.h>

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
#include "platform/ohos/codec_info_ohos.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/h264_sps.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::ohos {
namespace {

constexpr const char *kTag = "video";
constexpr int64_t kKeyframeRequestIntervalMicros = 300000;
constexpr size_t kMaxQueuedFrames = 60;
constexpr size_t kMaxPendingTags = 32;
constexpr auto kIdleWake = std::chrono::milliseconds(500);
/** 等空闲输入缓冲的时限：解码器满了说明输出还没送走，丢掉这一帧并从关键帧重来。 */
constexpr auto kInputWait = std::chrono::milliseconds(20);

/** OHNativeWindow 引用（NativeObjectReference / Unreference 配对）。 */
class WindowRef {
public:
    WindowRef() = default;
    explicit WindowRef(OHNativeWindow *window) : window_(window) {
        if (window_ != nullptr) OH_NativeWindow_NativeObjectReference(window_);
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
        if (window_ != nullptr) OH_NativeWindow_NativeObjectUnreference(window_);
    }
    OHNativeWindow *get() const { return window_; }

private:
    OHNativeWindow *window_ = nullptr;
};

struct QueuedFrame {
    std::vector<std::byte> data;
    int64_t captureMicros;
};

struct FreeInput {
    uint32_t index;
    OH_AVBuffer *buffer;
};

/**
 * 解码器与回调共享的状态。回调可能在解码器销毁后才执行完，所以由解码器与回调各持一份 shared_ptr；
 * 销毁解码器前置 closed，迟到的回调什么也不做。
 */
struct CodecState {
    std::mutex mutex;
    std::condition_variable inputReady;
    std::deque<FreeInput> inputs;
    std::deque<std::pair<int64_t, int64_t>> tags;  // pts → 采集时刻
    bool closed = false;
    bool failed = false;
    bool surface = false;
    OH_AVCodec *codec = nullptr;
    std::shared_ptr<ReceiverCounters> counters;
};

void onError(OH_AVCodec *, int32_t errorCode, void *user) {
    auto *state = static_cast<std::shared_ptr<CodecState> *>(user)->get();
    std::lock_guard<std::mutex> lock(state->mutex);
    if (state->closed) return;
    state->failed = true;
    state->inputReady.notify_all();
    log::warn(kTag, "解码器出错（" + std::to_string(errorCode) + "），等待关键帧后重建");
}

void onStreamChanged(OH_AVCodec *, OH_AVFormat *format, void *user) {
    auto *state = static_cast<std::shared_ptr<CodecState> *>(user)->get();
    int32_t width = 0;
    int32_t height = 0;
    // 裁剪后的有效尺寸（API 12）；取不到时用缓冲尺寸。
    if (!OH_AVFormat_GetIntValue(format, OH_MD_KEY_VIDEO_PIC_WIDTH, &width) ||
        !OH_AVFormat_GetIntValue(format, OH_MD_KEY_VIDEO_PIC_HEIGHT, &height)) {
        OH_AVFormat_GetIntValue(format, OH_MD_KEY_WIDTH, &width);
        OH_AVFormat_GetIntValue(format, OH_MD_KEY_HEIGHT, &height);
    }
    if (width > 0 && height > 0) {
        state->counters->width.store(width);
        state->counters->height.store(height);
    }
}

void onNeedInput(OH_AVCodec *, uint32_t index, OH_AVBuffer *buffer, void *user) {
    auto *state = static_cast<std::shared_ptr<CodecState> *>(user)->get();
    std::lock_guard<std::mutex> lock(state->mutex);
    if (state->closed) return;
    state->inputs.push_back({index, buffer});
    state->inputReady.notify_all();
}

void onNewOutput(OH_AVCodec *codec, uint32_t index, OH_AVBuffer *buffer, void *user) {
    auto *state = static_cast<std::shared_ptr<CodecState> *>(user)->get();
    int64_t capture = kNoCaptureTime;
    bool surface = false;
    {
        std::lock_guard<std::mutex> lock(state->mutex);
        if (state->closed) return;
        surface = state->surface;
        OH_AVCodecBufferAttr attr{};
        if (OH_AVBuffer_GetBufferAttr(buffer, &attr) == AV_ERR_OK) {
            while (!state->tags.empty() && state->tags.front().first < attr.pts) state->tags.pop_front();
            if (!state->tags.empty() && state->tags.front().first == attr.pts) {
                capture = state->tags.front().second;
                state->tags.pop_front();
            }
        }
    }
    // 解出就送显示（不设抖动缓冲）；还没有画面组件时只解码，直接释放。
    if (surface) {
        OH_VideoDecoder_RenderOutputBuffer(codec, index);
    } else {
        OH_VideoDecoder_FreeOutputBuffer(codec, index);
    }
    state->counters->framesDecoded.fetch_add(1, std::memory_order_relaxed);
    state->counters->latency.record(capture);
}

}  // namespace

class OhosVideoRenderer final : public VideoRenderer {
public:
    OhosVideoRenderer(void *target, std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters)
        : requestKeyframe_(std::move(requestKeyframe)),
          counters_(std::move(counters)),
          pendingWindow_(static_cast<OHNativeWindow *>(target)) {
        thread_ = std::thread([this] { run(); });
    }

    ~OhosVideoRenderer() override { stop(); }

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
        pendingWindow_ = WindowRef(static_cast<OHNativeWindow *>(target));
        windowChanged_ = true;
        const uint64_t request = ++windowRequests_;
        signal_.notify_one();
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
        {
            std::lock_guard<std::mutex> lock(mutex_);
            window_ = pendingWindow_;
        }
        std::deque<QueuedFrame> batch;
        for (;;) {
            bool windowChanged = false;
            bool overflowed = false;
            uint64_t windowRequest = 0;
            WindowRef nextWindow;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                signal_.wait_for(lock, kIdleWake, [this] { return stopped_.load() || !queue_.empty() || windowChanged_; });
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
            for (auto &frame : batch) {
                if (stopped_.load()) break;
                decode(frame);
            }
            batch.clear();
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

    bool switchWindow(const WindowRef &next) {
        if (next.get() == window_.get()) return false;
        const bool bothSurfaces = state_ != nullptr && window_.get() != nullptr && next.get() != nullptr;
        window_ = next;
        if (bothSurfaces && OH_VideoDecoder_SetSurface(state_->codec, window_.get()) == AV_ERR_OK) return false;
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
        // 解码器在回调里报过错：在这里（回调线程以外）销毁它，从下一个关键帧重建。
        if (state_ != nullptr && codecFailed()) {
            releaseCodec();
            waitingForKeyframe_ = true;
        }
        if (sps != nullptr && pps != nullptr && !ensureCodec(*sps, *pps)) return drop();
        if (state_ == nullptr || (waitingForKeyframe_ && !hasIdr)) return drop();
        if (!queueInput(data, frame.data.size(), frame.captureMicros, hasIdr)) return drop();
        if (hasIdr) waitingForKeyframe_ = false;
    }

    bool codecFailed() {
        std::lock_guard<std::mutex> lock(state_->mutex);
        return state_->failed;
    }

    bool ensureCodec(const NalUnit &sps, const NalUnit &pps) {
        std::vector<uint8_t> newSps(sps.data, sps.data + sps.size);
        std::vector<uint8_t> newPps(pps.data, pps.data + pps.size);
        if (state_ != nullptr && newSps == sps_ && newPps == pps_) return true;
        releaseCodec();
        int width = 0;
        int height = 0;
        if (!parseSpsSize(sps.data, sps.size, width, height)) {
            log::warn(kTag, "无法解析 SPS");
            return false;
        }
        OH_AVCodec *codec = OH_VideoDecoder_CreateByMime(OH_AVCODEC_MIMETYPE_VIDEO_AVC);
        if (codec == nullptr) {
            log::warn(kTag, "找不到 H.264 解码器（AVCodec）");
            return false;
        }
        auto state = std::make_shared<CodecState>();
        state->codec = codec;
        state->counters = counters_;
        state->surface = window_.get() != nullptr;
        // 回调的 userData 指向一份 shared_ptr：解码器销毁后才执行完的回调仍能安全访问状态。
        auto *holder = new std::shared_ptr<CodecState>(state);
        OH_AVCodecCallback callbacks{onError, onStreamChanged, onNeedInput, onNewOutput};
        OH_AVErrCode result = OH_VideoDecoder_RegisterCallback(codec, callbacks, holder);
        OH_AVFormat *format = OH_AVFormat_Create();
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_WIDTH, width);
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_HEIGHT, height);
        // 只解码时输出到内存缓冲，要指定像素格式；输出到窗口时由系统选择。
        if (window_.get() == nullptr) OH_AVFormat_SetIntValue(format, OH_MD_KEY_PIXEL_FORMAT, AV_PIXEL_FORMAT_NV12);
        // 实时解码：不为平滑播放攒帧（docs/04 §5 的解码器一栏）。
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_VIDEO_ENABLE_LOW_LATENCY, 1);
        if (result == AV_ERR_OK) result = OH_VideoDecoder_Configure(codec, format);
        OH_AVFormat_Destroy(format);
        if (result == AV_ERR_OK && window_.get() != nullptr) result = OH_VideoDecoder_SetSurface(codec, window_.get());
        if (result == AV_ERR_OK) result = OH_VideoDecoder_Prepare(codec);
        if (result == AV_ERR_OK) result = OH_VideoDecoder_Start(codec);
        if (result != AV_ERR_OK) {
            log::warn(kTag, "H.264 解码器启动失败（" + std::to_string(static_cast<int>(result)) + "）");
            {
                std::lock_guard<std::mutex> lock(state->mutex);
                state->closed = true;
            }
            OH_VideoDecoder_Destroy(codec);
            delete holder;
            return false;
        }
        state_ = std::move(state);
        holder_ = holder;
        sps_ = std::move(newSps);
        pps_ = std::move(newPps);
        counters_->width.store(width);
        counters_->height.store(height);
        const CodecInfo info = platform::describeCodec(false);
        counters_->setDecoder(info);
        log::info(kTag, "H.264 解码器已创建（" + info.name + "，" + std::to_string(width) + "×" + std::to_string(height) +
                            (window_.get() != nullptr ? "，输出到窗口）" : "，只解码）"));
        return true;
    }

    bool queueInput(const uint8_t *data, size_t size, int64_t captureMicros, bool keyframe) {
        FreeInput input{};
        {
            std::unique_lock<std::mutex> lock(state_->mutex);
            if (!state_->inputReady.wait_for(lock, kInputWait, [&] { return !state_->inputs.empty() || state_->failed; })) {
                return false;
            }
            if (state_->failed) return false;
            input = state_->inputs.front();
            state_->inputs.pop_front();
        }
        uint8_t *address = OH_AVBuffer_GetAddr(input.buffer);
        const int32_t capacity = OH_AVBuffer_GetCapacity(input.buffer);
        if (address == nullptr || capacity < 0 || static_cast<size_t>(capacity) < size) {
            // 帧比输入缓冲还大（极端码率）：交还空缓冲，丢掉这一帧。
            OH_AVCodecBufferAttr empty{0, 0, 0, AVCODEC_BUFFER_FLAGS_NONE};
            OH_AVBuffer_SetBufferAttr(input.buffer, &empty);
            OH_VideoDecoder_PushInputBuffer(state_->codec, input.index);
            return false;
        }
        std::memcpy(address, data, size);
        const int64_t pts = ++nextPts_;
        OH_AVCodecBufferAttr attr{pts, static_cast<int32_t>(size), 0,
                                  keyframe ? AVCODEC_BUFFER_FLAGS_SYNC_FRAME : AVCODEC_BUFFER_FLAGS_NONE};
        OH_AVBuffer_SetBufferAttr(input.buffer, &attr);
        {
            std::lock_guard<std::mutex> lock(state_->mutex);
            state_->tags.emplace_back(pts, captureMicros);
            while (state_->tags.size() > kMaxPendingTags) state_->tags.pop_front();
        }
        return OH_VideoDecoder_PushInputBuffer(state_->codec, input.index) == AV_ERR_OK;
    }

    void releaseCodec() {
        if (state_ == nullptr) return;
        OH_AVCodec *codec = state_->codec;
        {
            std::lock_guard<std::mutex> lock(state_->mutex);
            state_->closed = true;
            state_->inputs.clear();
        }
        OH_VideoDecoder_Stop(codec);
        OH_VideoDecoder_Destroy(codec);
        // Destroy 返回后不会再有回调，回调里那份 shared_ptr 可以释放了。
        delete holder_;
        holder_ = nullptr;
        state_.reset();
        sps_.clear();
        pps_.clear();
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::thread thread_;
    std::atomic<bool> stopped_{false};

    std::mutex mutex_;
    std::condition_variable signal_;
    std::deque<QueuedFrame> queue_;
    bool overflowed_ = false;
    WindowRef pendingWindow_;
    bool windowChanged_ = false;
    std::condition_variable applied_;
    uint64_t windowRequests_ = 0;
    uint64_t windowApplied_ = 0;

    // 以下只在解码线程上访问。
    WindowRef window_;
    std::shared_ptr<CodecState> state_;
    std::shared_ptr<CodecState> *holder_ = nullptr;
    std::vector<uint8_t> sps_;
    std::vector<uint8_t> pps_;
    int64_t nextPts_ = 0;
    bool waitingForKeyframe_ = true;
    int64_t lastKeyframeRequest_ = 0;
};

}  // namespace gorc::video::ohos

namespace gorc::video {

int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe,
                       std::shared_ptr<ReceiverCounters> counters, std::unique_ptr<VideoRenderer> &out) {
    out = std::make_unique<ohos::OhosVideoRenderer>(renderTarget, std::move(requestKeyframe), std::move(counters));
    return GORC_OK;
}

}  // namespace gorc::video
