// macOS 视频源（docs/02 §3.5、docs/04 §7）：ScreenCaptureKit 采集主显示器，或合成测试画面；都交给 VideoToolbox 编码。
//
// 屏幕采集：NV12（BT.709 limited）直接从 IOSurface 送编码器，零拷贝；只有内容变化时 ScreenCaptureKit 才给完整帧，
// 画面静止时用最后一帧每秒重编一次保活，收到关键帧请求时立即重编，接收端随时可以起播。
// 合成测试画面不需要“屏幕录制”权限，用于引擎自检与 ctest（不弹系统授权窗口）。
#import <CoreGraphics/CoreGraphics.h>
#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>

#include "gorc/engine.h"
#include "platform/apple/h264_encoder_apple.hpp"
#include "util/log.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::apple {
class ScreenSource;
}

// ScreenCaptureKit 的回调对象。owner 是裸指针：ScreenSource::stop 先停流并排空队列，之后才释放 owner。
@interface GorcScreenStreamOutput : NSObject <SCStreamOutput, SCStreamDelegate>
@property(nonatomic, assign) gorc::video::apple::ScreenSource *owner;
@end

namespace gorc::video::apple {
namespace {

constexpr const char *kTag = "video";

/** 按长边上限等比缩放，宽高取偶数（硬件编码器要求，docs/04 §3.3）。 */
void fitSize(int sourceWidth, int sourceHeight, int maxLongSide, int &width, int &height) {
    const double scale = std::min(1.0, static_cast<double>(maxLongSide) / std::max(sourceWidth, sourceHeight));
    width = std::max(2, static_cast<int>(std::lround(sourceWidth * scale)) & ~1);
    height = std::max(2, static_cast<int>(std::lround(sourceHeight * scale)) & ~1);
}

dispatch_source_t startTimer(dispatch_queue_t queue, double intervalSeconds, dispatch_block_t handler) {
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue);
    const auto interval = static_cast<uint64_t>(intervalSeconds * NSEC_PER_SEC);
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, static_cast<int64_t>(interval)), interval,
                              interval / 10);
    dispatch_source_set_event_handler(timer, handler);
    dispatch_resume(timer);
    return timer;
}

void stopTimer(dispatch_source_t timer, dispatch_queue_t queue) {
    if (timer == nil) return;
    dispatch_source_cancel(timer);
    // 取消不会打断正在执行的处理函数：在同一串行队列上同步一次，确保之后不再有回调。
    dispatch_sync(queue, ^{
                  });
}

}  // namespace

// ---- 屏幕采集 ------------------------------------------------------------------------------------

class ScreenSource final : public EncodedVideoSource {
public:
    ScreenSource(const SenderOptions &options, EncodedFrameSink sink) : options_(options), sink_(std::move(sink)) {}
    ~ScreenSource() override { stop(); }

    int start();
    void requestKeyframe() override { keyframeRequested_.store(true); }
    void stop() override;

    /** 在 queue_ 上调用。 */
    void onScreenFrame(CVPixelBufferRef buffer) {
        if (stopped_.load()) return;
        encode(buffer);
        CVPixelBufferRetain(buffer);
        if (lastBuffer_ != nullptr) CVPixelBufferRelease(lastBuffer_);
        lastBuffer_ = buffer;
    }

    void onStreamStopped(NSError *error) {
        log::warn(kTag, "屏幕采集意外停止（" + std::to_string(static_cast<long>(error.code)) + "）");
    }

private:
    void encode(CVPixelBufferRef buffer) {
        const double now = CACurrentMediaTime();
        encoder_->encode(buffer, now, keyframeRequested_.exchange(false));
        lastEncodeTime_ = now;
    }

    // 静止画面保活与按需关键帧（docs/04 §7）：ScreenCaptureKit 在内容不变时不给新帧。
    void onIdleTimer() {
        if (stopped_.load() || lastBuffer_ == nullptr) return;
        const double idle = CACurrentMediaTime() - lastEncodeTime_;
        if ((keyframeRequested_.load() && idle > 0.05) || idle >= 1.0) encode(lastBuffer_);
    }

    const SenderOptions options_;
    EncodedFrameSink sink_;
    std::unique_ptr<H264Encoder> encoder_;
    dispatch_queue_t queue_ = nil;
    dispatch_source_t idleTimer_ = nil;
    SCStream *stream_ = nil;
    GorcScreenStreamOutput *output_ = nil;
    CVPixelBufferRef lastBuffer_ = nullptr;
    double lastEncodeTime_ = 0;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
    bool started_ = false;
};

int ScreenSource::start() {
    // 未授权时不去碰 ScreenCaptureKit：它会弹出系统授权窗口。授权由应用按需调用 gorc_screen_capture_permission(1)。
    if (!CGPreflightScreenCaptureAccess()) {
        log::warn(kTag, "没有屏幕录制权限，无法开始屏幕采集");
        return GORC_ERR_PERMISSION_DENIED;
    }
    dispatch_semaphore_t contentReady = dispatch_semaphore_create(0);
    __block SCShareableContent *content = nil;
    __block NSInteger contentError = 0;
    [SCShareableContent getShareableContentExcludingDesktopWindows:NO
                                               onScreenWindowsOnly:YES
                                                 completionHandler:^(SCShareableContent *result, NSError *error) {
                                                   content = result;
                                                   contentError = error != nil ? error.code : 0;
                                                   dispatch_semaphore_signal(contentReady);
                                                 }];
    if (dispatch_semaphore_wait(contentReady, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC)) != 0) {
        log::warn(kTag, "枚举显示器超时");
        return GORC_ERR_TIMEOUT;
    }
    if (content == nil) {
        log::warn(kTag, "枚举显示器失败（" + std::to_string(static_cast<long>(contentError)) + "）");
        return contentError == SCStreamErrorUserDeclined ? GORC_ERR_PERMISSION_DENIED : GORC_ERR_INTERNAL;
    }
    const CGDirectDisplayID mainDisplay = CGMainDisplayID();
    SCDisplay *display = nil;
    for (SCDisplay *candidate in content.displays) {
        if (candidate.displayID == mainDisplay) display = candidate;
    }
    if (display == nil) display = content.displays.firstObject;
    if (display == nil) return GORC_ERR_NOT_FOUND;

    // SCDisplay 的宽高是点；按显示模式的像素尺寸算，Retina 屏才不会被降成一半清晰度。
    int pixelWidth = static_cast<int>(display.width);
    int pixelHeight = static_cast<int>(display.height);
    if (CGDisplayModeRef mode = CGDisplayCopyDisplayMode(display.displayID)) {
        pixelWidth = static_cast<int>(CGDisplayModeGetPixelWidth(mode));
        pixelHeight = static_cast<int>(CGDisplayModeGetPixelHeight(mode));
        CGDisplayModeRelease(mode);
    }
    int width = 0;
    int height = 0;
    fitSize(pixelWidth, pixelHeight, options_.maxLongSide, width, height);

    encoder_ = H264Encoder::create(width, height, options_.fps, options_.bitrateKbps, sink_);
    if (!encoder_) return GORC_ERR_INTERNAL;

    SCStreamConfiguration *configuration = [[SCStreamConfiguration alloc] init];
    configuration.width = static_cast<size_t>(width);
    configuration.height = static_cast<size_t>(height);
    configuration.minimumFrameInterval = CMTimeMake(1, options_.fps);
    configuration.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    configuration.colorMatrix = kCGDisplayStreamYCbCrMatrix_ITU_R_709_2;
    configuration.showsCursor = options_.showCursor ? YES : NO;
    // 多留两个缓冲：保活要一直持有最后一帧，默认的 3 个会让采集偶尔等缓冲。
    configuration.queueDepth = 5;

    SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:display excludingWindows:@[]];
    queue_ = dispatch_queue_create("com.go.rc.engine.screen-capture", DISPATCH_QUEUE_SERIAL);
    output_ = [[GorcScreenStreamOutput alloc] init];
    output_.owner = this;
    stream_ = [[SCStream alloc] initWithFilter:filter configuration:configuration delegate:output_];
    NSError *addError = nil;
    if (![stream_ addStreamOutput:output_ type:SCStreamOutputTypeScreen sampleHandlerQueue:queue_ error:&addError]) {
        log::warn(kTag, "添加采集输出失败（" + std::to_string(static_cast<long>(addError.code)) + "）");
        return GORC_ERR_INTERNAL;
    }
    dispatch_semaphore_t started = dispatch_semaphore_create(0);
    __block NSInteger startError = 0;
    [stream_ startCaptureWithCompletionHandler:^(NSError *error) {
      startError = error != nil ? error.code : 0;
      dispatch_semaphore_signal(started);
    }];
    if (dispatch_semaphore_wait(started, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC)) != 0) {
        log::warn(kTag, "启动屏幕采集超时");
        return GORC_ERR_TIMEOUT;
    }
    if (startError != 0) {
        log::warn(kTag, "启动屏幕采集失败（" + std::to_string(static_cast<long>(startError)) + "）");
        return startError == SCStreamErrorUserDeclined ? GORC_ERR_PERMISSION_DENIED : GORC_ERR_INTERNAL;
    }
    started_ = true;
    ScreenSource *self = this;
    idleTimer_ = startTimer(queue_, 0.1, ^{
      self->onIdleTimer();
    });
    log::info(kTag, "屏幕采集已开始（主显示器 " + std::to_string(pixelWidth) + "×" + std::to_string(pixelHeight) +
                        " → " + std::to_string(width) + "×" + std::to_string(height) + "）");
    return GORC_OK;
}

void ScreenSource::stop() {
    if (stopped_.exchange(true)) return;
    if (stream_ != nil && started_) {
        dispatch_semaphore_t stoppedSignal = dispatch_semaphore_create(0);
        [stream_ stopCaptureWithCompletionHandler:^(NSError *) {
          dispatch_semaphore_signal(stoppedSignal);
        }];
        dispatch_semaphore_wait(stoppedSignal, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC));
    }
    if (queue_ != nil) {
        stopTimer(idleTimer_, queue_);
        idleTimer_ = nil;
        dispatch_sync(queue_, ^{
                      });
    }
    output_.owner = nullptr;
    stream_ = nil;
    output_ = nil;
    if (encoder_) encoder_->stop();
    if (lastBuffer_ != nullptr) {
        CVPixelBufferRelease(lastBuffer_);
        lastBuffer_ = nullptr;
    }
}

// ---- 合成测试画面 --------------------------------------------------------------------------------

class TestPatternSource final : public EncodedVideoSource {
public:
    TestPatternSource(const SenderOptions &options, EncodedFrameSink sink) : options_(options), sink_(std::move(sink)) {}
    ~TestPatternSource() override { stop(); }

    int start() {
        // 16:9，长边取上限（合成画面没有“原始尺寸”，fitSize 只会缩小）。
        width_ = std::max(16, options_.maxLongSide) & ~1;
        height_ = (width_ * 9 / 16) & ~1;
        NSDictionary *attributes = @{
            (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
            (__bridge NSString *)kCVPixelBufferWidthKey : @(width_),
            (__bridge NSString *)kCVPixelBufferHeightKey : @(height_),
            (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
        };
        if (CVPixelBufferPoolCreate(kCFAllocatorDefault, nullptr, (__bridge CFDictionaryRef)attributes, &pool_) !=
            kCVReturnSuccess) {
            return GORC_ERR_INTERNAL;
        }
        encoder_ = H264Encoder::create(width_, height_, options_.fps, options_.bitrateKbps, sink_);
        if (!encoder_) return GORC_ERR_INTERNAL;
        queue_ = dispatch_queue_create("com.go.rc.engine.test-pattern", DISPATCH_QUEUE_SERIAL);
        TestPatternSource *self = this;
        timer_ = startTimer(queue_, 1.0 / options_.fps, ^{
          self->onTick();
        });
        log::info(kTag, "合成测试画面已开始（" + std::to_string(width_) + "×" + std::to_string(height_) + "）");
        return GORC_OK;
    }

    void requestKeyframe() override { keyframeRequested_.store(true); }

    void stop() override {
        if (stopped_.exchange(true)) return;
        if (queue_ != nil) stopTimer(timer_, queue_);
        timer_ = nil;
        if (encoder_) encoder_->stop();
        if (pool_ != nullptr) {
            CVPixelBufferPoolRelease(pool_);
            pool_ = nullptr;
        }
    }

private:
    // 亮度是随帧移动的斜条纹，色度固定：每帧都不同，编码器不会因为静止画面而省略内容。
    void onTick() {
        if (stopped_.load()) return;
        CVPixelBufferRef buffer = nullptr;
        if (CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool_, &buffer) != kCVReturnSuccess) return;
        CVPixelBufferLockBaseAddress(buffer, 0);
        auto *luma = static_cast<uint8_t *>(CVPixelBufferGetBaseAddressOfPlane(buffer, 0));
        const size_t lumaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0);
        for (int y = 0; y < height_; ++y) {
            uint8_t *row = luma + static_cast<size_t>(y) * lumaStride;
            for (int x = 0; x < width_; ++x) {
                row[x] = static_cast<uint8_t>(16 + ((x + y + static_cast<int>(frameIndex_ * 4)) / 8 % 2) * 200);
            }
        }
        auto *chroma = static_cast<uint8_t *>(CVPixelBufferGetBaseAddressOfPlane(buffer, 1));
        const size_t chromaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1);
        for (int y = 0; y < height_ / 2; ++y) std::memset(chroma + static_cast<size_t>(y) * chromaStride, 128, chromaStride);
        CVPixelBufferUnlockBaseAddress(buffer, 0);
        encoder_->encode(buffer, CACurrentMediaTime(), keyframeRequested_.exchange(false));
        CVPixelBufferRelease(buffer);
        ++frameIndex_;
    }

    const SenderOptions options_;
    EncodedFrameSink sink_;
    std::unique_ptr<H264Encoder> encoder_;
    CVPixelBufferPoolRef pool_ = nullptr;
    dispatch_queue_t queue_ = nil;
    dispatch_source_t timer_ = nil;
    int width_ = 0;
    int height_ = 0;
    uint64_t frameIndex_ = 0;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
};

}  // namespace gorc::video::apple

@implementation GorcScreenStreamOutput

- (void)stream:(SCStream *)stream didOutputSampleBuffer:(CMSampleBufferRef)sampleBuffer ofType:(SCStreamOutputType)type {
    (void)stream;
    gorc::video::apple::ScreenSource *owner = self.owner;
    if (owner == nullptr || type != SCStreamOutputTypeScreen || !CMSampleBufferIsValid(sampleBuffer)) return;
    // 只有 Complete 帧带新画面；Idle（内容没变）、Blank 等状态没有可编码的图像。
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, false);
    if (attachments == nullptr || CFArrayGetCount(attachments) == 0) return;
    NSDictionary *info = (__bridge NSDictionary *)CFArrayGetValueAtIndex(attachments, 0);
    NSNumber *status = info[SCStreamFrameInfoStatus];
    if (status == nil || status.integerValue != SCFrameStatusComplete) return;
    CVPixelBufferRef buffer = CMSampleBufferGetImageBuffer(sampleBuffer);
    if (buffer != nullptr) owner->onScreenFrame(buffer);
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    (void)stream;
    gorc::video::apple::ScreenSource *owner = self.owner;
    if (owner != nullptr) owner->onStreamStopped(error);
}

@end

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    @autoreleasepool {
        if (options.source == GORC_VIDEO_SOURCE_TEST_PATTERN) {
            auto source = std::make_unique<apple::TestPatternSource>(options, std::move(sink));
            const int result = source->start();
            if (result != GORC_OK) return result;
            out = std::move(source);
            return GORC_OK;
        }
        auto source = std::make_unique<apple::ScreenSource>(options, std::move(sink));
        const int result = source->start();
        if (result != GORC_OK) return result;
        out = std::move(source);
        return GORC_OK;
    }
}

int screenCapturePermission(bool request) {
    if (CGPreflightScreenCaptureAccess()) return 1;
    // 系统只在第一次请求时弹窗，之后需要用户到“系统设置 → 隐私与安全性 → 屏幕录制”手动开启。
    if (request) return CGRequestScreenCaptureAccess() ? 1 : 0;
    return 0;
}

}  // namespace gorc::video
