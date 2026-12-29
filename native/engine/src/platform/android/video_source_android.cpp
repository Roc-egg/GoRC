// Android 屏幕采集与编码（docs/02 §3.1、docs/04 §5 的 Android 一栏，B9 被控端，ADR-026）：
// MediaProjection 的虚拟显示器直接画进 AMediaCodec 的输入 Surface，编码输出整理成 Annex-B 后交给传输层，帧不经过 Java。
//
// - 一个采集线程独占编码器：取输出、应用参数、每 250 ms 看一次屏幕尺寸（旋转、折叠）。
// - 尺寸或帧率变化时重建编码器并把新的输入 Surface 换到同一个虚拟显示器上：Android 14 起一次授权只能建一个虚拟显示器。
// - 虚拟显示器只在内容变化时出新帧。静止时要关键帧（PLI、主控端刚连上）时编码器没有输入可编：等 200 ms 仍没有就重建
//   编码器，系统会把当前画面完整合成一次，新编码器的第一帧就是关键帧。
// - 用户在系统里停止共享后不再有画面，由宿主结束会话。
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "gorc/engine.h"
#include "platform/android/codec_info_android.hpp"
#include "platform/android/screen_capture_jni.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::android {
namespace {

constexpr const char *kTag = "video";
constexpr const char *kMime = "video/avc";
/** 手机只有一块可采集的屏幕，id 固定（0 表示“主显示器”，同样指它）。 */
constexpr int64_t kDisplayId = 1;

// MediaCodecInfo / MediaFormat 的常量，NDK 头文件没有给出。
constexpr int kColorFormatSurface = 0x7F000789;
constexpr int kProfileHigh = 0x08;
constexpr int kLevel51 = 0x8000;
constexpr int kBitrateModeCbr = 2;
constexpr uint32_t kFlagKeyframe = 1;

/** 只在开始、PLI 与显式请求时出关键帧，避免周期性码率尖峰（docs/04 §5）。 */
constexpr int kKeyframeIntervalSeconds = 3600;
/** 画面停下后再重复最后一帧几次：最后一个包丢了时接收端才有后续包可以发现并请求重传。 */
constexpr int64_t kRepeatFrameMicros = 100000;
constexpr int64_t kDequeueTimeoutMicros = 10000;
constexpr int64_t kGeometryPollMicros = 250000;
constexpr int64_t kKeyframeWaitMicros = 200000;
/** 两次重建之间的最短间隔：静止画面上连续的关键帧请求不应让编码器反复重建。 */
constexpr int64_t kRebuildIntervalMicros = 1000000;
constexpr auto kRetryDelay = std::chrono::milliseconds(200);

void setCommonFormat(AMediaFormat *format, int width, int height, const SenderOptions &options) {
    AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, kMime);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, width);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, height);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, options.bitrateKbps * 1000);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, options.fps);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, kKeyframeIntervalSeconds);
    AMediaFormat_setInt64(format, "repeat-previous-frame-after", kRepeatFrameMicros);
    // 高刷屏会以 120 Hz 送帧：超出目标帧率的在进编码器之前丢掉（Android 10 起，更早的版本忽略）。
    AMediaFormat_setFloat(format, "max-fps-to-encoder", static_cast<float>(options.fps));
}

/** 低延迟与画质相关的可选键；个别编码器遇到不支持的组合会拒绝配置，那时退回只有必需键的格式。 */
void setTunedFormat(AMediaFormat *format) {
    AMediaFormat_setInt32(format, "priority", 0);
    AMediaFormat_setInt32(format, "latency", 1);
    AMediaFormat_setInt32(format, "max-bframes", 0);
    AMediaFormat_setInt32(format, "prepend-sps-pps-to-idr-frames", 1);
    AMediaFormat_setInt32(format, "bitrate-mode", kBitrateModeCbr);
    AMediaFormat_setInt32(format, "profile", kProfileHigh);
    AMediaFormat_setInt32(format, "level", kLevel51);
    // BT.709 有限范围，与其他平台的编码输出一致。
    AMediaFormat_setInt32(format, "color-standard", 1);
    AMediaFormat_setInt32(format, "color-transfer", 3);
    AMediaFormat_setInt32(format, "color-range", 2);
}

}  // namespace

class AndroidScreenSource final : public EncodedVideoSource {
public:
    AndroidScreenSource(const SenderOptions &options, EncodedFrameSink sink)
        : options_(options), pending_(options), sink_(std::move(sink)) {}
    ~AndroidScreenSource() override { stop(); }

    int start() {
        const int permission = platform::screenCaptureState(false);
        if (permission < 0) return permission;
        if (permission == 0) {
            log::warn(kTag, "还没有允许共享屏幕，无法开始屏幕采集");
            return GORC_ERR_PERMISSION_DENIED;
        }
        if (!platform::readScreenGeometry(geometry_)) return GORC_ERR_PERMISSION_DENIED;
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

    void requestKeyframe() override { keyframeRequested_.store(true); }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(mutex_);
        pending_ = options;
        optionsChanged_ = true;
    }

    int selectDisplay(int64_t displayId) override {
        return displayId == 0 || displayId == kDisplayId ? GORC_OK : GORC_ERR_NOT_FOUND;
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(mutex_);
        return state_;
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        if (thread_.joinable()) thread_.join();
        releaseEncoder();
    }

private:
    void run() {
        while (!stopped_.load()) {
            applyOptions();
            pollGeometry();
            if (codec_ == nullptr) {
                std::this_thread::sleep_for(kRetryDelay);
                if (!stopped_.load() && platform::screenCaptureState(false) == 1) rebuild();
                continue;
            }
            drain();
            serveKeyframeRequest();
        }
    }

    void applyOptions() {
        SenderOptions next;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (!optionsChanged_) return;
            optionsChanged_ = false;
            next = pending_;
        }
        const bool fpsChanged = next.fps != options_.fps;
        const bool bitrateChanged = next.bitrateKbps != options_.bitrateKbps;
        options_ = next;
        int width = 0;
        int height = 0;
        fitSize(geometry_.width, geometry_.height, options_.maxLongSide, width, height);
        if (width != width_ || height != height_ || fpsChanged) {
            rebuild();
        } else if (bitrateChanged && codec_ != nullptr) {
            AMediaFormat *parameters = AMediaFormat_new();
            AMediaFormat_setInt32(parameters, "video-bitrate", options_.bitrateKbps * 1000);
            AMediaCodec_setParameters(codec_, parameters);
            AMediaFormat_delete(parameters);
        }
        publishState();
    }

    /** 旋转、折叠屏展开时屏幕尺寸会变：按新尺寸重建，否则画面会被压扁或带黑边。 */
    void pollGeometry() {
        const int64_t now = clock::nowMicros();
        if (now - lastGeometryPoll_ < kGeometryPollMicros) return;
        lastGeometryPoll_ = now;
        platform::ScreenGeometry current;
        if (!platform::readScreenGeometry(current)) return;
        const bool resized = current.width != geometry_.width || current.height != geometry_.height;
        if (!resized && current.refreshRate == geometry_.refreshRate) return;
        geometry_ = current;
        if (resized) {
            log::info(kTag, "屏幕尺寸变为 " + std::to_string(current.width) + "×" + std::to_string(current.height));
            rebuild();
        }
        publishState();
    }

    void drain() {
        AMediaCodecBufferInfo info{};
        const ssize_t index = AMediaCodec_dequeueOutputBuffer(codec_, &info, kDequeueTimeoutMicros);
        if (index < 0) {
            const bool idle = index == AMEDIACODEC_INFO_TRY_AGAIN_LATER || index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
                              index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED;
            if (!idle) {
                log::warn(kTag, "H.264 编码器出错（" + std::to_string(static_cast<int>(index)) + "），重建");
                releaseEncoder();
            }
            return;
        }
        size_t capacity = 0;
        const uint8_t *buffer = AMediaCodec_getOutputBuffer(codec_, static_cast<size_t>(index), &capacity);
        if (buffer != nullptr && info.size > 0 && static_cast<size_t>(info.offset + info.size) <= capacity) {
            const uint8_t *data = buffer + info.offset;
            const auto size = static_cast<size_t>(info.size);
            if ((info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) != 0) {
                parameterSets_.assign(data, data + size);
            } else {
                emit(data, size, info);
            }
        }
        AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(index), false);
    }

    void emit(const uint8_t *data, size_t size, const AMediaCodecBufferInfo &info) {
        const bool keyframe = (info.flags & kFlagKeyframe) != 0;
        std::vector<std::byte> frame;
        frame.reserve(size + parameterSets_.size());
        // 接收端从关键帧前的 SPS/PPS 起播；编码器不支持自动前置时由这里补上。
        if (keyframe && !startsWithSps(data, size)) append(frame, parameterSets_.data(), parameterSets_.size());
        append(frame, data, size);
        if (keyframe) waitingSince_ = 0;
        // Surface 输入的时间戳来自系统合成，与引擎时钟同为 CLOCK_MONOTONIC；个别机型不是，差得离谱时改用当前时刻。
        const int64_t now = clock::nowMicros();
        const int64_t age = now - info.presentationTimeUs;
        const int64_t captured = age >= 0 && age < 1000000 ? info.presentationTimeUs : now;
        sink_(std::move(frame), static_cast<double>(captured) / 1e6, keyframe);
    }

    static bool startsWithSps(const uint8_t *data, size_t size) {
        const auto nals = splitAnnexB(data, std::min<size_t>(size, 64));
        for (const NalUnit &nal : nals) {
            if (nal.type() == kNalAud) continue;
            return nal.type() == kNalSps;
        }
        return false;
    }

    static void append(std::vector<std::byte> &out, const uint8_t *data, size_t size) {
        const auto *bytes = reinterpret_cast<const std::byte *>(data);
        out.insert(out.end(), bytes, bytes + size);
    }

    void serveKeyframeRequest() {
        const int64_t now = clock::nowMicros();
        if (keyframeRequested_.exchange(false) && waitingSince_ == 0) {
            waitingSince_ = now;
            AMediaFormat *parameters = AMediaFormat_new();
            AMediaFormat_setInt32(parameters, "request-sync", 0);
            AMediaCodec_setParameters(codec_, parameters);
            AMediaFormat_delete(parameters);
        }
        if (waitingSince_ != 0 && now - waitingSince_ > kKeyframeWaitMicros && now - lastRebuild_ > kRebuildIntervalMicros) {
            rebuild();
        }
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
        lastRebuild_ = clock::nowMicros();
        waitingSince_ = 0;
        fitSize(geometry_.width, geometry_.height, options_.maxLongSide, width_, height_);
        codec_ = configureCodec(true);
        if (codec_ == nullptr) codec_ = configureCodec(false);
        if (codec_ == nullptr) return false;
        media_status_t status = AMediaCodec_createInputSurface(codec_, &window_);
        if (status == AMEDIA_OK) status = AMediaCodec_start(codec_);
        if (status != AMEDIA_OK) {
            log::warn(kTag, "H.264 编码器启动失败（" + std::to_string(static_cast<int>(status)) + "）");
            return false;
        }
        if (!platform::attachCaptureSurface(window_, width_, height_)) {
            log::warn(kTag, "无法把屏幕画面接到编码器");
            return false;
        }
        attached_ = true;
        encoderInfo_ = platform::describeCodec(codec_);
        publishState();
        log::info(kTag, "H.264 编码器已创建（" + encoderInfo_.name + "，" + std::to_string(width_) + "×" + std::to_string(height_) + "，" +
                            std::to_string(options_.fps) + " fps，" + std::to_string(options_.bitrateKbps) + " kbps）");
        return true;
    }

    AMediaCodec *configureCodec(bool tuned) {
        AMediaCodec *codec = AMediaCodec_createEncoderByType(kMime);
        if (codec == nullptr) {
            log::warn(kTag, "找不到 H.264 编码器（MediaCodec）");
            return nullptr;
        }
        AMediaFormat *format = AMediaFormat_new();
        setCommonFormat(format, width_, height_, options_);
        if (tuned) setTunedFormat(format);
        const media_status_t status = AMediaCodec_configure(codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        AMediaFormat_delete(format);
        if (status == AMEDIA_OK) return codec;
        log::warn(kTag, std::string("H.264 编码器不接受") + (tuned ? "低延迟" : "基本") + "参数（" +
                            std::to_string(static_cast<int>(status)) + "）");
        AMediaCodec_delete(codec);
        return nullptr;
    }

    /** 先摘下虚拟显示器的输出再释放：反过来系统会往已销毁的 Surface 写。 */
    void releaseEncoder() {
        if (attached_) platform::detachCaptureSurface();
        attached_ = false;
        if (codec_ != nullptr) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
        }
        if (window_ != nullptr) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        parameterSets_.clear();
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

    // start 之后只在采集线程上访问；stop 在线程结束后访问。
    SenderOptions options_;
    platform::ScreenGeometry geometry_;
    AMediaCodec *codec_ = nullptr;
    CodecInfo encoderInfo_;
    ANativeWindow *window_ = nullptr;
    bool attached_ = false;
    int width_ = 0;
    int height_ = 0;
    std::vector<uint8_t> parameterSets_;
    int64_t lastGeometryPoll_ = 0;
    int64_t lastRebuild_ = 0;
    int64_t waitingSince_ = 0;  // 已请求、还没等到关键帧的起点；0 表示没有

    std::mutex mutex_;
    SenderOptions pending_;
    bool optionsChanged_ = false;
    SenderState state_;

    EncodedFrameSink sink_;
    std::atomic<bool> keyframeRequested_{false};
    std::atomic<bool> stopped_{false};
    std::thread thread_;
};

}  // namespace gorc::video::android

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    // 合成测试画面只在桌面实现：手机上的联调直接用真实屏幕。
    if (options.source != GORC_VIDEO_SOURCE_SCREEN) return GORC_ERR_NOT_SUPPORTED;
    auto source = std::make_unique<android::AndroidScreenSource>(options, std::move(sink));
    const int result = source->start();
    if (result != GORC_OK) return result;
    out = std::move(source);
    return GORC_OK;
}

int screenCapturePermission(bool request) { return platform::screenCaptureState(request); }

int listDisplays(std::vector<DisplayInfo> &out) {
    const int state = platform::screenCaptureState(false);
    if (state < 0) return state;
    platform::ScreenGeometry geometry;
    if (!platform::readScreenGeometry(geometry)) return GORC_OK;  // 还没开始共享：暂时没有可采集的屏幕
    DisplayInfo display;
    display.id = android::kDisplayId;
    display.width = geometry.width;
    display.height = geometry.height;
    display.refreshRate = geometry.refreshRate > 0 ? geometry.refreshRate : kDefaultRefreshRate;
    display.scalePercent = geometry.scalePercent;
    display.primary = true;
    out.push_back(std::move(display));
    return GORC_OK;
}

}  // namespace gorc::video
