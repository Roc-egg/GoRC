// iOS 屏幕共享（docs/02 §3.2、docs/04 §5 的 iOS 一栏，ADR-032）：iOS 27 起画面来自主应用里的 ScreenCaptureKit，更早的版本来自
// ReplayKit 广播扩展。Swift 宿主把每一帧经 gorc_screen_frame_submit 直接送进来，这里按编码尺寸缩放、按屏幕方向转正后交给
// VideoToolbox，帧不经过 Kotlin。
//
// - 扩展的内存上限约 50 MB：最多留着正在用的和刚到的两帧原始画面，编码用的缓冲来自固定大小的池。
// - 系统只在屏幕变化时给帧。静止时要关键帧（PLI、主控端刚连上）就把最后编码的那一帧再编一次。
// - 宿主没有声明能送画面（GORC_SCREEN_FEED_NONE）时屏幕采集返回“不支持”，应用据此知道自己不能被控。
#import <CoreImage/CoreImage.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <VideoToolbox/VideoToolbox.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>

#include "gorc/engine.h"
#include "platform/apple/h264_encoder_apple.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::apple {
namespace {

constexpr const char *kTag = "video";
constexpr int64_t kDisplayId = 1;
constexpr OSType kPixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
/** 画面停下后再重复最后一帧几次：最后一个包丢了时接收端才有后续包可以发现并请求重传。 */
constexpr auto kIdleInterval = std::chrono::milliseconds(100);
constexpr int kMaxRepeats = 3;
/** 换了尺寸却建不起编码器时多久再试：每次失败都会记日志，不能太密。 */
constexpr auto kCreateRetryInterval = std::chrono::seconds(1);

/** Core Foundation 对象的持有者（CFRetain / CFRelease 配对）。 */
template <typename T>
class Ref {
public:
    Ref() = default;
    /** 接管一个已经 +1 的引用。 */
    static Ref adopt(T value) {
        Ref ref;
        ref.value_ = value;
        return ref;
    }
    static Ref retain(T value) {
        if (value != nullptr) CFRetain(value);
        return adopt(value);
    }
    Ref(Ref &&other) noexcept : value_(std::exchange(other.value_, nullptr)) {}
    Ref &operator=(Ref &&other) noexcept {
        if (this != &other) {
            reset();
            value_ = std::exchange(other.value_, nullptr);
        }
        return *this;
    }
    Ref(const Ref &) = delete;
    Ref &operator=(const Ref &) = delete;
    ~Ref() { reset(); }
    void reset() {
        if (value_ != nullptr) CFRelease(value_);
        value_ = nullptr;
    }
    T get() const { return value_; }
    explicit operator bool() const { return value_ != nullptr; }

private:
    T value_ = nullptr;
};

/** 顺时针转多少度才是正的。取值与 CGImagePropertyOrientation 相同，ReplayKit 与 ScreenCaptureKit 用它标注横屏的帧。 */
int rotationOf(int orientation) {
    switch (orientation) {
        case 3:
            return 180;
        case 8:
            return 90;
        case 6:
            return 270;
        default:
            return 0;
    }
}

struct ScreenFrame {
    Ref<CVPixelBufferRef> buffer;
    int rotation = 0;
    int64_t captureMicros = 0;
};

/** 宿主给来的最新一帧；进程内唯一，编码源与 C 接口都经它交换。 */
class ScreenFeed {
public:
    static ScreenFeed &shared() {
        static auto *screen = new ScreenFeed();  // 不析构：系统可能在进程退出期间还在送帧
        return *screen;
    }

    void setState(int state) {
        std::lock_guard<std::mutex> lock(mutex_);
        state_ = state;
        if (state != GORC_SCREEN_FEED_ACTIVE) {
            latest_ = {};
            width_ = 0;
            height_ = 0;
        }
        changed_.notify_all();
    }

    int state() {
        std::lock_guard<std::mutex> lock(mutex_);
        return state_;
    }

    void submit(CVPixelBufferRef buffer, int orientation) {
        ScreenFrame frame{Ref<CVPixelBufferRef>::retain(buffer), rotationOf(orientation), clock::nowMicros()};
        std::lock_guard<std::mutex> lock(mutex_);
        if (state_ != GORC_SCREEN_FEED_ACTIVE) return;
        const bool sideways = frame.rotation == 90 || frame.rotation == 270;
        width_ = static_cast<int>(sideways ? CVPixelBufferGetHeight(buffer) : CVPixelBufferGetWidth(buffer));
        height_ = static_cast<int>(sideways ? CVPixelBufferGetWidth(buffer) : CVPixelBufferGetHeight(buffer));
        latest_ = std::move(frame);
        changed_.notify_all();
    }

    /** 转正后的屏幕尺寸；还没有收到过帧时返回 false。 */
    bool size(int &width, int &height) {
        std::lock_guard<std::mutex> lock(mutex_);
        width = width_;
        height = height_;
        return width_ > 0;
    }

    std::mutex mutex_;
    std::condition_variable changed_;
    /** 没有人取走的最新一帧：主控端连上时屏幕可能是静止的，要靠它出第一张画面。 */
    ScreenFrame latest_;

private:
    int state_ = GORC_SCREEN_FEED_NONE;
    int width_ = 0;
    int height_ = 0;
};

/** 把一帧缩放并转正到目标尺寸。iOS 16 起用 VideoToolbox（省内存），更早的版本用 Core Image。 */
class FrameTransformer {
public:
    ~FrameTransformer() {
        if (@available(iOS 16.0, *)) closeSessions();
    }

    bool configure(int width, int height) {
        width_ = width;
        height_ = height;
        pool_ = createPool(width, height);
        sidewaysPool_.reset();
        return static_cast<bool>(pool_);
    }

    Ref<CVPixelBufferRef> transform(CVPixelBufferRef source, int rotation) {
        auto output = allocate(pool_.get());
        if (!output) return output;
        bool done = false;
        if (@available(iOS 16.0, *)) {
            done = transformWithVideoToolbox(source, rotation, output.get());
            if (!done) {
                // 与编码会话一样，切到后台时可能被系统收回：换新的再试一次。
                closeSessions();
                done = transformWithVideoToolbox(source, rotation, output.get());
            }
        } else {
            done = transformWithCoreImage(source, rotation, output.get());
        }
        if (!done) output.reset();
        return output;
    }

private:
    void closeSessions() API_AVAILABLE(ios(16.0)) {
        if (transfer_) VTPixelTransferSessionInvalidate((VTPixelTransferSessionRef)transfer_.get());
        if (rotate_) VTPixelRotationSessionInvalidate((VTPixelRotationSessionRef)rotate_.get());
        transfer_.reset();
        rotate_.reset();
    }

    static Ref<CVPixelBufferPoolRef> createPool(int width, int height) {
        NSDictionary *attributes = @{
            (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey : @(kPixelFormat),
            (__bridge NSString *)kCVPixelBufferWidthKey : @(width),
            (__bridge NSString *)kCVPixelBufferHeightKey : @(height),
            (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
        };
        CVPixelBufferPoolRef pool = nullptr;
        CVPixelBufferPoolCreate(kCFAllocatorDefault, nullptr, (__bridge CFDictionaryRef)attributes, &pool);
        return Ref<CVPixelBufferPoolRef>::adopt(pool);
    }

    static Ref<CVPixelBufferRef> allocate(CVPixelBufferPoolRef pool) {
        CVPixelBufferRef buffer = nullptr;
        if (pool != nullptr) CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &buffer);
        return Ref<CVPixelBufferRef>::adopt(buffer);
    }

    bool transformWithVideoToolbox(CVPixelBufferRef source, int rotation, CVPixelBufferRef output) API_AVAILABLE(ios(16.0)) {
        if (!transfer_) {
            VTPixelTransferSessionRef session = nullptr;
            if (VTPixelTransferSessionCreate(kCFAllocatorDefault, &session) != noErr) return false;
            VTSessionSetProperty(session, kVTPixelTransferPropertyKey_ScalingMode, kVTScalingMode_Normal);
            transfer_ = Ref<CFTypeRef>::adopt(session);
        }
        auto transfer = (VTPixelTransferSessionRef)transfer_.get();
        if (rotation == 0) return VTPixelTransferSessionTransferImage(transfer, source, output) == noErr;
        // 先缩小再旋转，要转的像素少得多。
        const bool sideways = rotation == 90 || rotation == 270;
        if (!sidewaysPool_) sidewaysPool_ = sideways ? createPool(height_, width_) : createPool(width_, height_);
        auto scaled = allocate(sidewaysPool_.get());
        if (!scaled || VTPixelTransferSessionTransferImage(transfer, source, scaled.get()) != noErr) return false;
        if (!rotate_) {
            VTPixelRotationSessionRef session = nullptr;
            if (VTPixelRotationSessionCreate(kCFAllocatorDefault, &session) != noErr) return false;
            rotate_ = Ref<CFTypeRef>::adopt(session);
        }
        CFStringRef angle = rotation == 90 ? kVTRotation_CW90 : rotation == 180 ? kVTRotation_180 : kVTRotation_CCW90;
        auto rotate = (VTPixelRotationSessionRef)rotate_.get();
        VTSessionSetProperty(rotate, kVTPixelRotationPropertyKey_Rotation, angle);
        return VTPixelRotationSessionRotateImage(rotate, scaled.get(), output) == noErr;
    }

    bool transformWithCoreImage(CVPixelBufferRef source, int rotation, CVPixelBufferRef output) {
        if (context_ == nil) context_ = [CIContext contextWithOptions:@{kCIContextCacheIntermediates : @NO}];
        CIImage *image = [CIImage imageWithCVPixelBuffer:source];
        const CGImagePropertyOrientation turn = rotation == 90    ? kCGImagePropertyOrientationRight
                                                : rotation == 180 ? kCGImagePropertyOrientationDown
                                                : rotation == 270 ? kCGImagePropertyOrientationLeft
                                                                  : kCGImagePropertyOrientationUp;
        image = [image imageByApplyingCGOrientation:turn];
        image = [image imageByApplyingTransform:CGAffineTransformMakeScale(width_ / image.extent.size.width,
                                                                           height_ / image.extent.size.height)];
        [context_ render:image toCVPixelBuffer:output];
        return true;
    }

    int width_ = 0;
    int height_ = 0;
    Ref<CVPixelBufferPoolRef> pool_;
    Ref<CVPixelBufferPoolRef> sidewaysPool_;
    // iOS 16 才有这两个类型，成员只能存成通用引用。
    Ref<CFTypeRef> transfer_;
    Ref<CFTypeRef> rotate_;
    CIContext *context_ = nil;
};

class IosScreenSource final : public EncodedVideoSource {
public:
    IosScreenSource(const SenderOptions &options, EncodedFrameSink sink)
        : options_(options), sink_(std::move(sink)), screen_(ScreenFeed::shared()) {}
    ~IosScreenSource() override { stop(); }

    void start() {
        publishState();
        thread_ = std::thread([this] { run(); });
    }

    void requestKeyframe() override {
        std::lock_guard<std::mutex> lock(screen_.mutex_);
        keyframeRequested_ = true;
        screen_.changed_.notify_all();
    }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(screen_.mutex_);
        pending_ = std::make_unique<SenderOptions>(options);
        screen_.changed_.notify_all();
    }

    int selectDisplay(int64_t displayId) override {
        return displayId == 0 || displayId == kDisplayId ? GORC_OK : GORC_ERR_NOT_FOUND;
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(stateMutex_);
        return state_;
    }

    void stop() override {
        {
            std::lock_guard<std::mutex> lock(screen_.mutex_);
            if (stopped_) return;
            stopped_ = true;
            screen_.changed_.notify_all();
        }
        if (thread_.joinable()) thread_.join();
        encoder_.reset();
    }

private:
    void run() {
        while (true) {
            @autoreleasepool {
                ScreenFrame frame;
                std::unique_ptr<SenderOptions> next;
                bool keyframe = false;
                {
                    std::unique_lock<std::mutex> lock(screen_.mutex_);
                    screen_.changed_.wait_for(lock, waitTime(), [this] {
                        return stopped_ || pending_ != nullptr || keyframeRequested_ || (screen_.latest_.buffer && frameDue());
                    });
                    if (stopped_) return;
                    next = std::move(pending_);
                    keyframe = std::exchange(keyframeRequested_, false);
                    if (frameDue()) frame = std::exchange(screen_.latest_, {});
                }
                if (next != nullptr) applyOptions(*next);
                if (frame.buffer) {
                    source_ = std::move(frame);
                    encodeSource(keyframe);
                } else if (source_.buffer && retryDue()) {
                    // 上一帧没有编成，屏幕又没有变化：不会再有新的帧，用留着的原始画面补上。
                    source_.captureMicros = clock::nowMicros();
                    encodeSource(true);
                } else if (last_ && (keyframe || (repeats_ < kMaxRepeats && sinceLastEncode() >= kIdleInterval))) {
                    if (!keyframe) repeats_++;
                    submit(last_.get(), clock::nowMicros(), keyframe);
                    if (encoder_ != nullptr) encoder_->flush();
                }
            }
        }
    }

    bool retryDue() const {
        if (encoder_ == nullptr) return retry_ && sinceLastEncode() >= kCreateRetryInterval;
        return (retry_ || encoder_->lost()) && sinceLastEncode() >= kIdleInterval;
    }
    std::chrono::microseconds sinceLastEncode() const { return std::chrono::microseconds(clock::nowMicros() - lastEncode_); }
    /** 高刷屏送帧比目标帧率快：没到时间的先不取，到时取到的就是最新的。 */
    bool frameDue() const { return sinceLastEncode() >= std::chrono::microseconds(800000 / std::max(1, options_.fps)); }
    std::chrono::microseconds waitTime() const {
        const auto due = std::chrono::microseconds(800000 / std::max(1, options_.fps)) - sinceLastEncode();
        return due.count() > 0 ? due : std::chrono::duration_cast<std::chrono::microseconds>(kIdleInterval);
    }

    void applyOptions(const SenderOptions &next) {
        const bool resized = next.maxLongSide != options_.maxLongSide;
        if (encoder_ != nullptr && next.bitrateKbps != options_.bitrateKbps) encoder_->setBitrate(next.bitrateKbps);
        if (encoder_ != nullptr && next.fps != options_.fps) encoder_->setFrameRate(next.fps);
        options_ = next;
        // 屏幕静止时不会有新的帧，用留着的原始画面按新尺寸重编；用缩小过的那一帧的话，提高画质后仍是糊的。
        if (resized && source_.buffer) {
            source_.captureMicros = clock::nowMicros();
            encodeSource(false);
        }
        publishState();
    }

    void encodeSource(bool keyframe) {
        const ScreenFrame &frame = source_;
        const bool sideways = frame.rotation == 90 || frame.rotation == 270;
        const auto bufferWidth = static_cast<int>(CVPixelBufferGetWidth(frame.buffer.get()));
        const auto bufferHeight = static_cast<int>(CVPixelBufferGetHeight(frame.buffer.get()));
        int width = 0;
        int height = 0;
        fitSize(sideways ? bufferHeight : bufferWidth, sideways ? bufferWidth : bufferHeight, options_.maxLongSide, width, height);
        if (encoder_ == nullptr || encoder_->width() != width || encoder_->height() != height) {
            encoder_.reset();
            encoder_ = H264Encoder::create(width, height, options_.fps, options_.bitrateKbps, sink_);
            if (encoder_ == nullptr || !transformer_.configure(width, height)) {
                encoder_.reset();
                retry_ = true;
                lastEncode_ = clock::nowMicros();
                log::warn(kTag, "无法创建 H.264 编码器，稍后再试");
                return;
            }
            keyframe = true;
            log::info(kTag, "屏幕共享编码为 " + std::to_string(width) + "×" + std::to_string(height));
            publishState();
        }
        auto output = transformer_.transform(frame.buffer.get(), frame.rotation);
        if (!output) {
            if (!retry_) log::warn(kTag, "缩放屏幕画面失败，稍后再试");
            retry_ = true;
            lastEncode_ = clock::nowMicros();
            return;
        }
        last_ = std::move(output);
        repeats_ = 0;
        submit(last_.get(), frame.captureMicros, keyframe);
    }

    void submit(CVPixelBufferRef buffer, int64_t captureMicros, bool keyframe) {
        if (encoder_ == nullptr) return;
        lastEncode_ = clock::nowMicros();
        // 编码器要求时间戳递增：重复的帧用当前时刻，之后到的新帧可能更早一点。
        lastStamp_ = std::max(captureMicros, lastStamp_ + 1);
        retry_ = !encoder_->encode(buffer, static_cast<double>(lastStamp_) / 1e6, keyframe);
    }

    void publishState() {
        SenderState next;
        screen_.size(next.sourceWidth, next.sourceHeight);
        next.refreshRate = kDefaultRefreshRate;
        next.width = encoder_ != nullptr ? encoder_->width() : 0;
        next.height = encoder_ != nullptr ? encoder_->height() : 0;
        next.fps = options_.fps;
        next.bitrateKbps = options_.bitrateKbps;
        if (encoder_ != nullptr) next.encoder = encoder_->info();
        std::lock_guard<std::mutex> lock(stateMutex_);
        state_ = next;
    }

    // start 之后只在编码线程上访问。
    SenderOptions options_;
    std::unique_ptr<H264Encoder> encoder_;
    FrameTransformer transformer_;
    ScreenFrame source_;            // 最近一帧原始画面
    Ref<CVPixelBufferRef> last_;  // 它缩放转正后的结果，要关键帧时直接再编一次
    int repeats_ = 0;
    bool retry_ = false;  // 上一次没有编成，要再来一次
    int64_t lastEncode_ = 0;
    int64_t lastStamp_ = 0;

    // 由 screen_.mutex_ 保护：与“有新帧”用同一个条件变量等待。
    std::unique_ptr<SenderOptions> pending_;
    bool keyframeRequested_ = false;
    bool stopped_ = false;

    std::mutex stateMutex_;
    SenderState state_;

    EncodedFrameSink sink_;
    ScreenFeed &screen_;
    std::thread thread_;
};

}  // namespace
}  // namespace gorc::video::apple

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    const int state = apple::ScreenFeed::shared().state();
    if (options.source != GORC_VIDEO_SOURCE_SCREEN || state == GORC_SCREEN_FEED_NONE) return GORC_ERR_NOT_SUPPORTED;
    if (state == GORC_SCREEN_FEED_IDLE) return GORC_ERR_PERMISSION_DENIED;
    auto source = std::make_unique<apple::IosScreenSource>(options, std::move(sink));
    source->start();
    out = std::move(source);
    return GORC_OK;
}

// 系统的共享窗口由 Swift 宿主弹出（会话一开始就弹），这里的 request 不用再做什么。
int screenCapturePermission(bool) {
    switch (apple::ScreenFeed::shared().state()) {
        case GORC_SCREEN_FEED_ACTIVE:
            return 1;
        case GORC_SCREEN_FEED_IDLE:
            return 0;
        default:
            return GORC_ERR_NOT_SUPPORTED;
    }
}

int listDisplays(std::vector<DisplayInfo> &out) {
    auto &screen = apple::ScreenFeed::shared();
    if (screen.state() == GORC_SCREEN_FEED_NONE) return GORC_ERR_NOT_SUPPORTED;
    DisplayInfo display;
    if (!screen.size(display.width, display.height)) return GORC_OK;  // 系统还没有给第一帧
    display.id = apple::kDisplayId;
    display.refreshRate = kDefaultRefreshRate;
    display.primary = true;
    out.push_back(std::move(display));
    return GORC_OK;
}

int setScreenFeedState(int state) {
    apple::ScreenFeed::shared().setState(state);
    return GORC_OK;
}

int submitScreenFrame(void *pixelBuffer, int orientation) {
    apple::ScreenFeed::shared().submit(static_cast<CVPixelBufferRef>(pixelBuffer), orientation);
    return GORC_OK;
}

}  // namespace gorc::video
