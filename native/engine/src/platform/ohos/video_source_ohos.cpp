// 鸿蒙屏幕采集与编码（docs/02 §3.3、docs/04 §5 的 HarmonyOS 一栏，ADR-031）：ScreenShare 把屏幕按编码尺寸画进
// OH_VideoEncoder 的输入窗口，编码输出整理成 Annex-B 后交给传输层，帧不经过 Kotlin。
//
// - 控制线程独占编码器的创建与销毁：应用参数、跟随屏幕旋转、编码器出错后重建。编码输出在系统的回调线程上直接交给传输层。
// - 每次会话都要用户在系统弹窗里允许共享屏幕；断线重连、改画质只重建编码器，不会再弹一次（见 screen_share_ohos.hpp）。
// - 鸿蒙被控端只共享画面，不接受操作（ADR-031）。
#include <multimedia/player_framework/native_avbuffer.h>
#include <multimedia/player_framework/native_avcodec_base.h>
#include <multimedia/player_framework/native_avcodec_videoencoder.h>
#include <multimedia/player_framework/native_avformat.h>
#include <native_window/external_window.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "gorc/engine.h"
#include "platform/ohos/codec_info_ohos.hpp"
#include "platform/ohos/screen_share_ohos.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::ohos {
namespace {

constexpr const char *kTag = "video";
/** 手机只采集默认屏幕，id 固定（0 表示“主显示器”，同样指它）。 */
constexpr int64_t kDisplayId = 1;
constexpr auto kControlInterval = std::chrono::milliseconds(200);
constexpr int kLimitedRange = 0;
constexpr int kBt709 = 1;

/**
 * 编码器与回调共享的状态。回调可能在编码器销毁后才执行完，所以两边各持一份 shared_ptr；销毁前置 closed，
 * 迟到的回调什么也不做，也就不会再调用 sink。
 */
struct EncoderState {
    std::mutex mutex;
    bool closed = false;
    bool failed = false;
    bool producing = false;
    std::vector<uint8_t> parameterSets;
    EncodedFrameSink sink;
};

using StateRef = std::shared_ptr<EncoderState>;

EncoderState &stateOf(void *user) { return **static_cast<StateRef *>(user); }

bool startsWithSps(const uint8_t *data, size_t size) {
    for (const NalUnit &nal : splitAnnexB(data, std::min<size_t>(size, 64))) {
        if (nal.type() == kNalAud) continue;
        return nal.type() == kNalSps;
    }
    return false;
}

void append(std::vector<std::byte> &out, const uint8_t *data, size_t size) {
    const auto *bytes = reinterpret_cast<const std::byte *>(data);
    out.insert(out.end(), bytes, bytes + size);
}

/** 输出时间戳就是画进输入窗口时设的那个；单位在不同系统版本上是微秒或纳秒，都对不上时用当前时刻。 */
int64_t captureTime(int64_t pts) {
    const int64_t now = clock::nowMicros();
    for (const int64_t candidate : {pts, pts / 1000}) {
        if (now - candidate >= 0 && now - candidate < 1000000) return candidate;
    }
    return now;
}

void onError(OH_AVCodec *, int32_t code, void *user) {
    EncoderState &state = stateOf(user);
    std::lock_guard<std::mutex> lock(state.mutex);
    if (state.closed) return;
    state.failed = true;
    log::warn(kTag, "H.264 编码器出错（" + std::to_string(code) + "），重建");
}

void onStreamChanged(OH_AVCodec *, OH_AVFormat *, void *) {}
void onNeedInput(OH_AVCodec *, uint32_t, OH_AVBuffer *, void *) {}

void onNewOutput(OH_AVCodec *codec, uint32_t index, OH_AVBuffer *buffer, void *user) {
    EncoderState &state = stateOf(user);
    std::lock_guard<std::mutex> lock(state.mutex);
    if (state.closed) return;
    OH_AVCodecBufferAttr attr{};
    const uint8_t *address = OH_AVBuffer_GetAddr(buffer);
    if (address != nullptr && OH_AVBuffer_GetBufferAttr(buffer, &attr) == AV_ERR_OK && attr.size > 0) {
        const uint8_t *data = address + attr.offset;
        const auto size = static_cast<size_t>(attr.size);
        const bool keyframe = (attr.flags & AVCODEC_BUFFER_FLAGS_SYNC_FRAME) != 0;
        if ((attr.flags & AVCODEC_BUFFER_FLAGS_CODEC_DATA) != 0 && !keyframe) {
            state.parameterSets.assign(data, data + size);
        } else {
            std::vector<std::byte> frame;
            frame.reserve(size + state.parameterSets.size());
            // 接收端从关键帧前的 SPS/PPS 起播，系统只在编码开始时单独给一次。
            if (keyframe && !startsWithSps(data, size)) append(frame, state.parameterSets.data(), state.parameterSets.size());
            append(frame, data, size);
            if (!std::exchange(state.producing, true)) log::info(kTag, "编码器已输出第一帧（" + std::to_string(size) + " 字节）");
            state.sink(std::move(frame), static_cast<double>(captureTime(attr.pts)) / 1e6, keyframe);
        }
    }
    OH_VideoEncoder_FreeOutputBuffer(codec, index);
}

class OhosScreenSource final : public EncodedVideoSource {
public:
    OhosScreenSource(const SenderOptions &options, EncodedFrameSink sink, std::shared_ptr<ScreenShare> share)
        : options_(options), pending_(options), sink_(std::move(sink)), share_(std::move(share)) {}
    ~OhosScreenSource() override { stop(); }

    int start() {
        if (!readScreenGeometry(geometry_)) return GORC_ERR_INTERNAL;
        if (!createEncoder()) {
            releaseEncoder();
            return GORC_ERR_INTERNAL;
        }
        log::info(kTag, "屏幕采集已开始（" + std::to_string(geometry_.width) + "×" + std::to_string(geometry_.height) + " @" +
                            std::to_string(geometry_.refreshRate) + " Hz → " + std::to_string(width_) + "×" +
                            std::to_string(height_) + "）");
        thread_ = std::thread([this] { run(); });
        return GORC_OK;
    }

    void requestKeyframe() override {
        std::lock_guard<std::mutex> lock(mutex_);
        keyframeRequested_ = true;
        wake_.notify_all();
    }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(mutex_);
        pending_ = options;
        optionsChanged_ = true;
        wake_.notify_all();
    }

    int selectDisplay(int64_t displayId) override {
        return displayId == 0 || displayId == kDisplayId ? GORC_OK : GORC_ERR_NOT_FOUND;
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(mutex_);
        return state_;
    }

    void stop() override {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (stopped_) return;
            stopped_ = true;
            wake_.notify_all();
        }
        if (thread_.joinable()) thread_.join();
        releaseEncoder();
    }

private:
    void run() {
        while (true) {
            SenderOptions next;
            bool changed = false;
            bool keyframe = false;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                wake_.wait_for(lock, kControlInterval, [this] { return stopped_ || optionsChanged_ || keyframeRequested_; });
                if (stopped_) return;
                changed = std::exchange(optionsChanged_, false);
                keyframe = std::exchange(keyframeRequested_, false);
                next = pending_;
            }
            // 用户在系统里停止了共享：不再有画面，等会话结束。
            if (share_->ended()) continue;
            if (changed) applyOptions(next);
            followGeometry();
            if (codec_ == nullptr || encoderFailed()) {
                rebuild();
            } else if (keyframe) {
                setParameter(OH_MD_KEY_REQUEST_I_FRAME, 1);
                share_->redraw();
            }
        }
    }

    bool encoderFailed() {
        std::lock_guard<std::mutex> lock(encoder_->mutex);
        return encoder_->failed;
    }

    void applyOptions(const SenderOptions &next) {
        const bool fpsChanged = next.fps != options_.fps;
        const bool bitrateChanged = next.bitrateKbps != options_.bitrateKbps;
        options_ = next;
        int width = 0;
        int height = 0;
        fitSize(geometry_.width, geometry_.height, options_.maxLongSide, width, height);
        if (width != width_ || height != height_ || fpsChanged) {
            rebuild();
        } else if (bitrateChanged && codec_ != nullptr) {
            OH_AVFormat *format = OH_AVFormat_Create();
            OH_AVFormat_SetLongValue(format, OH_MD_KEY_BITRATE, static_cast<int64_t>(options_.bitrateKbps) * 1000);
            OH_VideoEncoder_SetParameter(codec_, format);
            OH_AVFormat_Destroy(format);
        }
        publishState();
    }

    void followGeometry() {
        ScreenGeometry current;
        if (!readScreenGeometry(current)) return;
        const bool resized = current.width != geometry_.width || current.height != geometry_.height;
        if (!resized && current.refreshRate == geometry_.refreshRate) return;
        geometry_ = current;
        if (resized) {
            log::info(kTag, "屏幕尺寸变为 " + std::to_string(current.width) + "×" + std::to_string(current.height));
            rebuild();
        }
        publishState();
    }

    void setParameter(const char *key, int32_t value) {
        OH_AVFormat *format = OH_AVFormat_Create();
        OH_AVFormat_SetIntValue(format, key, value);
        OH_VideoEncoder_SetParameter(codec_, format);
        OH_AVFormat_Destroy(format);
    }

    void rebuild() {
        releaseEncoder();
        if (!createEncoder()) {
            releaseEncoder();
            log::warn(kTag, "重建 H.264 编码器失败，稍后再试");
        }
        publishState();
    }

    bool createEncoder() {
        fitSize(geometry_.width, geometry_.height, options_.maxLongSide, width_, height_);
        if (!openCodec(true) && !openCodec(false)) return false;
        if (OH_VideoEncoder_GetSurface(codec_, &window_) != AV_ERR_OK || window_ == nullptr) return false;
        if (OH_VideoEncoder_Prepare(codec_) != AV_ERR_OK || OH_VideoEncoder_Start(codec_) != AV_ERR_OK) {
            log::warn(kTag, "H.264 编码器启动失败");
            return false;
        }
        started_ = true;
        if (!share_->attach(window_, width_, height_, options_.fps)) {
            log::warn(kTag, "无法把屏幕画面接到编码器");
            return false;
        }
        encoderInfo_ = platform::describeCodec(true);
        publishState();
        log::info(kTag, "H.264 编码器已创建（" + encoderInfo_.name + "，" + std::to_string(width_) + "×" + std::to_string(height_) + "，" +
                            std::to_string(options_.fps) + " fps，" + std::to_string(options_.bitrateKbps) + " kbps）");
        return true;
    }

    /** [tuned] 带上低延迟与色彩信息；个别机型不接受时退回只有必需键的格式。 */
    bool openCodec(bool tuned) {
        codec_ = OH_VideoEncoder_CreateByMime(OH_AVCODEC_MIMETYPE_VIDEO_AVC);
        if (codec_ == nullptr) {
            log::warn(kTag, "找不到 H.264 编码器");
            return false;
        }
        encoder_ = std::make_shared<EncoderState>();
        encoder_->sink = sink_;
        callbackRef_ = std::make_unique<StateRef>(encoder_);
        OH_AVCodecCallback callbacks{};
        callbacks.onError = &onError;
        callbacks.onStreamChanged = &onStreamChanged;
        callbacks.onNeedInputBuffer = &onNeedInput;
        callbacks.onNewOutputBuffer = &onNewOutput;
        OH_AVFormat *format = OH_AVFormat_Create();
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_WIDTH, width_);
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_HEIGHT, height_);
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_PIXEL_FORMAT, AV_PIXEL_FORMAT_RGBA);
        OH_AVFormat_SetDoubleValue(format, OH_MD_KEY_FRAME_RATE, options_.fps);
        OH_AVFormat_SetLongValue(format, OH_MD_KEY_BITRATE, static_cast<int64_t>(options_.bitrateKbps) * 1000);
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_VIDEO_ENCODE_BITRATE_MODE, BITRATE_MODE_CBR);
        // 负值：只有第一帧是关键帧，其余按需请求，避免周期性码率尖峰（docs/04 §5）。
        OH_AVFormat_SetIntValue(format, OH_MD_KEY_I_FRAME_INTERVAL, -1);
        if (tuned) {
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_PROFILE, AVC_PROFILE_HIGH);
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_VIDEO_ENABLE_LOW_LATENCY, 1);
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_RANGE_FLAG, kLimitedRange);
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_COLOR_PRIMARIES, kBt709);
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_TRANSFER_CHARACTERISTICS, kBt709);
            OH_AVFormat_SetIntValue(format, OH_MD_KEY_MATRIX_COEFFICIENTS, kBt709);
        }
        OH_AVErrCode result = OH_VideoEncoder_RegisterCallback(codec_, callbacks, callbackRef_.get());
        if (result == AV_ERR_OK) result = OH_VideoEncoder_Configure(codec_, format);
        OH_AVFormat_Destroy(format);
        if (result == AV_ERR_OK) return true;
        log::warn(kTag, std::string("H.264 编码器不接受") + (tuned ? "低延迟" : "基本") + "参数（" + std::to_string(result) + "）");
        releaseEncoder();
        return false;
    }

    /** 先摘下画面再销毁编码器：反过来图形线程会往已销毁的窗口画。 */
    void releaseEncoder() {
        if (window_ != nullptr) share_->detach();
        if (encoder_ != nullptr) {
            std::lock_guard<std::mutex> lock(encoder_->mutex);
            encoder_->closed = true;
        }
        if (codec_ != nullptr) {
            if (started_) OH_VideoEncoder_Stop(codec_);
            OH_VideoEncoder_Destroy(codec_);
            codec_ = nullptr;
        }
        started_ = false;
        if (window_ != nullptr) {
            OH_NativeWindow_DestroyNativeWindow(window_);
            window_ = nullptr;
        }
        callbackRef_.reset();
        encoder_.reset();
    }

    void publishState() {
        std::lock_guard<std::mutex> lock(mutex_);
        state_.sourceWidth = geometry_.width;
        state_.sourceHeight = geometry_.height;
        state_.refreshRate = geometry_.refreshRate > 0 ? geometry_.refreshRate : kDefaultRefreshRate;
        state_.width = width_;
        state_.height = height_;
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
        state_.encoder = encoderInfo_;
    }

    // start 之后只在控制线程上访问；stop 在线程结束后访问。
    SenderOptions options_;
    ScreenGeometry geometry_;
    OH_AVCodec *codec_ = nullptr;
    CodecInfo encoderInfo_;
    OHNativeWindow *window_ = nullptr;
    std::shared_ptr<EncoderState> encoder_;
    std::unique_ptr<StateRef> callbackRef_;
    bool started_ = false;
    int width_ = 0;
    int height_ = 0;

    std::mutex mutex_;
    std::condition_variable wake_;
    SenderOptions pending_;
    bool optionsChanged_ = false;
    bool keyframeRequested_ = false;
    bool stopped_ = false;
    SenderState state_;

    EncodedFrameSink sink_;
    std::shared_ptr<ScreenShare> share_;
    std::thread thread_;
};

}  // namespace
}  // namespace gorc::video::ohos

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    // 合成测试画面只在桌面实现：手机上的联调直接用真实屏幕。
    if (options.source != GORC_VIDEO_SOURCE_SCREEN) return GORC_ERR_NOT_SUPPORTED;
    auto share = ohos::ScreenShare::active();
    if (share == nullptr) {
        log::warn("video", "还没有允许共享屏幕，无法开始屏幕采集");
        return GORC_ERR_PERMISSION_DENIED;
    }
    auto source = std::make_unique<ohos::OhosScreenSource>(options, std::move(sink), std::move(share));
    const int result = source->start();
    if (result != GORC_OK) return result;
    out = std::move(source);
    return GORC_OK;
}

int screenCapturePermission(bool request) {
    if (ohos::ScreenShare::active() != nullptr) return 1;
    if (request) ohos::ScreenShare::request();
    return 0;
}

int stopScreenCapture() {
    ohos::ScreenShare::end();
    return GORC_OK;
}

int listDisplays(std::vector<DisplayInfo> &out) {
    ohos::ScreenGeometry geometry;
    if (!ohos::readScreenGeometry(geometry)) return GORC_OK;
    DisplayInfo display;
    display.id = ohos::kDisplayId;
    display.width = geometry.width;
    display.height = geometry.height;
    display.refreshRate = geometry.refreshRate > 0 ? geometry.refreshRate : kDefaultRefreshRate;
    display.scalePercent = geometry.scalePercent;
    display.primary = true;
    out.push_back(std::move(display));
    return GORC_OK;
}

}  // namespace gorc::video
