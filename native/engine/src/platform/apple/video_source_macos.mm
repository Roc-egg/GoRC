// macOS 视频源（docs/02 §3.5、docs/04 §7）：ScreenCaptureKit 采集主显示器，或合成测试画面；都交给 VideoToolbox 编码。
//
// 屏幕采集：NV12（BT.709 limited）直接从 IOSurface 送编码器，零拷贝；只有内容变化时 ScreenCaptureKit 才给完整帧，
// 画面静止时用最后一帧每秒重编一次保活，收到关键帧请求时立即重编，接收端随时可以起播。
// 推流中调整参数（画质档位）：改码率直接作用于编码器；改尺寸或帧率时更新 SCStream 配置，编码器跟随实际送来的缓冲尺寸重建，
// 所以配置生效前的旧尺寸帧照常编码，不会出现尺寸对不上的一帧。全部状态只在采集串行队列上修改。
// 显示器休眠后系统不再把它列为可采集的内容，也会中止正在进行的采集：开始前先点亮，采集期间不让它自己熄灭，意外停止后重新开始。
// 合成测试画面不需要“屏幕录制”权限，用于引擎自检与 ctest（不弹系统授权窗口）。
#import <CoreGraphics/CoreGraphics.h>
#import <Foundation/Foundation.h>
#import <IOKit/pwr_mgt/IOPMLib.h>
#import <QuartzCore/QuartzCore.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "platform/apple/h264_encoder_apple.hpp"
#include "platform/apple/privacy_screen_macos.hpp"
#include "session/session_unlock.hpp"
#include "util/log.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::apple {
class ScreenSource;
}

// ScreenCaptureKit 的回调对象。owner 是裸指针：ScreenSource::stop 先停流并排空队列，之后才释放 owner。
@interface GorcScreenStreamOutput : NSObject <SCStreamOutput, SCStreamDelegate>
@property(nonatomic, assign) gorc::video::apple::ScreenSource *owner;
/** 采集意外停止，要重新开始。记在这里而不是 owner 里：系统在自己的线程上通知，owner 可能正在释放。 */
@property(atomic) BOOL lost;
@end

namespace gorc::video::apple {
namespace {

constexpr const char *kTag = "video";

dispatch_source_t startTimer(dispatch_queue_t queue, double intervalSeconds, dispatch_block_t handler) {
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue);
    const auto interval = static_cast<uint64_t>(intervalSeconds * NSEC_PER_SEC);
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, static_cast<int64_t>(interval)), interval,
                              interval / 10);
    dispatch_source_set_event_handler(timer, handler);
    dispatch_resume(timer);
    return timer;
}

/** 同步取可采集的内容（显示器列表）；超时或失败返回 nil 并给出错误码。不要在主线程调用。 */
SCShareableContent *fetchShareableContent(int &result) {
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    __block SCShareableContent *content = nil;
    __block NSInteger errorCode = 0;
    [SCShareableContent getShareableContentExcludingDesktopWindows:NO
                                               onScreenWindowsOnly:YES
                                                 completionHandler:^(SCShareableContent *found, NSError *error) {
                                                   content = found;
                                                   errorCode = error != nil ? error.code : 0;
                                                   dispatch_semaphore_signal(ready);
                                                 }];
    if (dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC)) != 0) {
        log::warn(kTag, "枚举显示器超时");
        result = GORC_ERR_TIMEOUT;
        return nil;
    }
    if (content == nil) {
        log::warn(kTag, "枚举显示器失败（" + std::to_string(static_cast<long>(errorCode)) + "）");
        result = errorCode == SCStreamErrorUserDeclined ? GORC_ERR_PERMISSION_DENIED : GORC_ERR_INTERNAL;
        return nil;
    }
    result = GORC_OK;
    return content;
}

SCDisplay *findDisplay(SCShareableContent *content, CGDirectDisplayID id) {
    for (SCDisplay *candidate in content.displays) {
        if (candidate.displayID == id) return candidate;
    }
    return nil;
}

/** 整块显示器的内容过滤器，排除盖在上面的隐私屏（ADR-034）；excluded 为实际排除了的窗口。 */
SCContentFilter *displayFilter(SCShareableContent *content, SCDisplay *display, std::vector<CGWindowID> &excluded) {
    const std::vector<CGWindowID> covers = privacy::apple::coverWindows();
    NSMutableArray<SCWindow *> *windows = [NSMutableArray array];
    excluded.clear();
    for (SCWindow *window in content.windows) {
        if (std::find(covers.begin(), covers.end(), window.windowID) == covers.end()) continue;
        [windows addObject:window];
        excluded.push_back(window.windowID);
    }
    return [[SCContentFilter alloc] initWithDisplay:display excludingWindows:windows];
}

/** 刚出现的窗口要过一小会儿才进系统的内容列表，最多试这么多次。 */
constexpr int kFilterAttempts = 10;
constexpr useconds_t kFilterRetryMicros = 50'000;

/** excluded 是否已包含全部隐私屏窗口：漏掉一个，主控端看到的就是隐私屏而不是桌面。 */
bool coversAll(const std::vector<CGWindowID> &excluded) {
    const std::vector<CGWindowID> covers = privacy::apple::coverWindows();
    return std::all_of(covers.begin(), covers.end(), [&](CGWindowID id) {
        return std::find(excluded.begin(), excluded.end(), id) != excluded.end();
    });
}

/** 刚点亮的显示器要过一会儿才进系统的内容列表，最多试这么多次。 */
constexpr int kDisplayAttempts = 20;
constexpr useconds_t kDisplayRetryMicros = 100'000;
/** 采集意外停止后隔多久再试一次。 */
constexpr double kReopenIntervalSeconds = 2.0;
/** 采集期间隔多久看一眼显示器是否熄灭了。 */
constexpr double kDisplayCheckIntervalSeconds = 1.0;

/** 显示器当前是否可采集（已连接、未关闭）。 */
bool isActiveDisplay(CGDirectDisplayID id) {
    uint32_t count = 0;
    if (CGGetActiveDisplayList(0, nullptr, &count) != kCGErrorSuccess || count == 0) return false;
    std::vector<CGDirectDisplayID> ids(count);
    if (CGGetActiveDisplayList(count, ids.data(), &count) != kCGErrorSuccess) return false;
    return std::find(ids.begin(), ids.begin() + count, id) != ids.begin() + count;
}

/**
 * 在 SCStream 上执行一次带完成回调的更新并等它完成（最多 5 秒）。回调只发信号，不碰调用方的对象：
 * 超时返回后回调才到也不会访问已释放的内存。
 */
bool awaitStreamUpdate(void (^update)(void (^completion)(NSError *))) {
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    __block NSInteger errorCode = 0;
    update(^(NSError *error) {
      errorCode = error != nil ? error.code : 0;
      dispatch_semaphore_signal(done);
    });
    if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) != 0) return false;
    return errorCode == 0;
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
    void configure(const SenderOptions &options) override;
    int selectDisplay(int64_t displayId) override;
    SenderState state() override {
        std::lock_guard<std::mutex> lock(stateMutex_);
        return state_;
    }
    void stop() override;

    /** 按现在的隐私屏窗口更新内容过滤器，等它生效；不要在 queue_ 上调用。 */
    bool refreshFilter();

    /** 在 queue_ 上调用。 */
    void onScreenFrame(CVPixelBufferRef buffer) {
        if (stopped_.load()) return;
        encode(buffer);
        CVPixelBufferRetain(buffer);
        if (lastBuffer_ != nullptr) CVPixelBufferRelease(lastBuffer_);
        lastBuffer_ = buffer;
    }

private:
    /**
     * 在 queue_ 上调用。编码器跟随缓冲的实际尺寸：更改采集尺寸后，新尺寸的第一帧到达时才重建，
     * 在那之前的旧尺寸帧（以及用旧帧做的保活）仍由旧编码器处理，接收端不会收到尺寸与参数集不符的帧。
     */
    void encode(CVPixelBufferRef buffer) {
        const int width = static_cast<int>(CVPixelBufferGetWidth(buffer));
        const int height = static_cast<int>(CVPixelBufferGetHeight(buffer));
        if (!encoder_ || encoder_->width() != width || encoder_->height() != height) {
            if (encoder_) encoder_->stop();
            encoder_ = H264Encoder::create(width, height, options_.fps, options_.bitrateKbps, sink_);
            publishState();
            if (!encoder_) return;  // 失败已记录；下一帧或保活时再试
        }
        const double now = CACurrentMediaTime();
        encoder_->encode(buffer, now, keyframeRequested_.exchange(false));
        lastEncodeTime_ = now;
    }

    // 静止画面保活与按需关键帧（docs/04 §7）：ScreenCaptureKit 在内容不变时不给新帧。
    void onIdleTimer() {
        if (stopped_.load()) return;
        keepCapturing();
        if (lastBuffer_ == nullptr) return;
        const double idle = CACurrentMediaTime() - lastEncodeTime_;
        if ((keyframeRequested_.load() && idle > 0.05) || idle >= 1.0) encode(lastBuffer_);
    }

    /** 点亮显示器，按 options_ 建立并启动一路采集；preferred 不在时采主显示器。 */
    int openStream(CGDirectDisplayID preferred);
    /** 在 queue_ 上调用：显示器熄灭时点亮，采集意外停止时重新开始。 */
    void keepCapturing();
    /** 在 queue_ 上调用，见 [refreshFilter]。 */
    bool updateFilter();
    void applyOptions(const SenderOptions &next);
    void switchDisplay(CGDirectDisplayID target);
    /** 按显示器的显示模式取像素尺寸与刷新率（SCDisplay 的宽高是点，Retina 屏会被降成一半清晰度）。 */
    void readGeometry(SCDisplay *display);
    void publishState();

    SenderOptions options_;  // start 之后只在 queue_ 上读写
    EncodedFrameSink sink_;
    std::unique_ptr<H264Encoder> encoder_;
    dispatch_queue_t queue_ = nil;
    dispatch_source_t idleTimer_ = nil;
    SCStream *stream_ = nil;
    SCStreamConfiguration *configuration_ = nil;
    GorcScreenStreamOutput *output_ = nil;
    CVPixelBufferRef lastBuffer_ = nullptr;
    double lastEncodeTime_ = 0;
    double nextReopen_ = 0;
    double nextDisplayCheck_ = 0;
    IOPMAssertionID displayAwake_ = kIOPMNullAssertionID;  // 采集期间不让显示器自己熄灭
    CGDirectDisplayID displayId_ = kCGNullDirectDisplay;  // 正在采集的显示器
    std::vector<CGWindowID> excludedWindows_;             // 当前过滤器排除的隐私屏窗口
    int pixelWidth_ = 0;  // 显示器像素尺寸与刷新率，start 与换显示器时确定
    int pixelHeight_ = 0;
    int refreshRate_ = kDefaultRefreshRate;
    int captureWidth_ = 0;  // 交给 ScreenCaptureKit 的输出尺寸
    int captureHeight_ = 0;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
    bool started_ = false;
    std::mutex stateMutex_;
    SenderState state_;
};

namespace {

/** 正在采集的视频源：隐私屏出现时要逐个更新过滤器。 */
std::mutex activeSourcesMutex;
std::vector<ScreenSource *> activeSources;

}  // namespace

bool refreshCaptureFilters() {
    std::lock_guard<std::mutex> lock(activeSourcesMutex);
    bool updated = true;
    for (ScreenSource *source : activeSources) updated = source->refreshFilter() && updated;
    return updated;
}

bool ScreenSource::refreshFilter() {
    __block bool updated = false;
    ScreenSource *self = this;
    dispatch_sync(queue_, ^{
      updated = self->updateFilter();
    });
    return updated;
}

bool ScreenSource::updateFilter() {
    if (stopped_.load() || stream_ == nil) return true;  // 已经不采集了
    SCContentFilter *filter = nil;
    for (int attempt = 0; attempt < kFilterAttempts; ++attempt) {
        if (attempt > 0) usleep(kFilterRetryMicros);
        int result = GORC_OK;
        SCShareableContent *content = fetchShareableContent(result);
        SCDisplay *display = content != nil ? findDisplay(content, displayId_) : nil;
        if (display == nil) return false;
        filter = displayFilter(content, display, excludedWindows_);
        if (coversAll(excludedWindows_)) break;
        filter = nil;
    }
    if (filter == nil) {
        log::warn(kTag, "采集内容里找不到隐私屏的窗口");
        return false;
    }
    SCStream *stream = stream_;
    return awaitStreamUpdate(^(void (^completion)(NSError *)) {
      [stream updateContentFilter:filter completionHandler:completion];
    });
}

int ScreenSource::start() {
    // 未授权时不去碰 ScreenCaptureKit：它会弹出系统授权窗口。授权由应用按需调用 gorc_screen_capture_permission(1)。
    if (!CGPreflightScreenCaptureAccess()) {
        log::warn(kTag, "没有屏幕录制权限，无法开始屏幕采集");
        return GORC_ERR_PERMISSION_DENIED;
    }
    queue_ = dispatch_queue_create("com.go.rc.engine.screen-capture", DISPATCH_QUEUE_SERIAL);
    // 先采主显示器；换显示器由 selectDisplay 完成。
    const int opened = openStream(CGMainDisplayID());
    if (opened != GORC_OK) return opened;
    // 只看不动的远程会话没有键鼠操作，系统会当成没人在用，到时间就关显示器。
    if (IOPMAssertionCreateWithName(kIOPMAssertionTypePreventUserIdleDisplaySleep, kIOPMAssertionLevelOn,
                                    CFSTR("GoRC remote session"), &displayAwake_) != kIOReturnSuccess) {
        displayAwake_ = kIOPMNullAssertionID;
        log::warn(kTag, "无法阻止显示器自动熄灭");
    }
    ScreenSource *self = this;
    idleTimer_ = startTimer(queue_, 0.1, ^{
      self->onIdleTimer();
    });
    {
        std::lock_guard<std::mutex> lock(activeSourcesMutex);
        activeSources.push_back(this);
    }
    // 隐私屏可能正好在建立过滤器之后、登记之前出现，那一次更新没有包括这里。
    if (!coversAll(excludedWindows_)) refreshFilter();
    return GORC_OK;
}

int ScreenSource::openStream(CGDirectDisplayID preferred) {
    const bool asleep = CGDisplayIsAsleep(CGMainDisplayID()) != 0;
    if (asleep) {
        const int awake = session::wake();
        log::info(kTag, awake == GORC_OK ? "显示器原来熄灭着，已点亮" : "显示器熄灭着，没能点亮");
    }
    SCShareableContent *content = nil;
    SCDisplay *display = nil;
    for (int attempt = 0; attempt < (asleep ? kDisplayAttempts : 1) && display == nil && !stopped_.load(); ++attempt) {
        if (attempt > 0) usleep(kDisplayRetryMicros);
        int contentResult = GORC_OK;
        content = fetchShareableContent(contentResult);
        if (content == nil) return contentResult;
        display = findDisplay(content, preferred);
        if (display == nil) display = findDisplay(content, CGMainDisplayID());
        if (display == nil) display = content.displays.firstObject;
    }
    if (display == nil) {
        log::warn(kTag, "没有可采集的显示器：可能已熄灭、关机或没有连接");
        return GORC_ERR_NOT_FOUND;
    }
    readGeometry(display);
    fitSize(pixelWidth_, pixelHeight_, options_.maxLongSide, captureWidth_, captureHeight_);

    if (!encoder_ || encoder_->width() != captureWidth_ || encoder_->height() != captureHeight_) {
        if (encoder_) encoder_->stop();
        encoder_ = H264Encoder::create(captureWidth_, captureHeight_, options_.fps, options_.bitrateKbps, sink_);
        if (!encoder_) return GORC_ERR_INTERNAL;
    }

    configuration_ = [[SCStreamConfiguration alloc] init];
    configuration_.width = static_cast<size_t>(captureWidth_);
    configuration_.height = static_cast<size_t>(captureHeight_);
    configuration_.minimumFrameInterval = CMTimeMake(1, options_.fps);
    configuration_.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    configuration_.colorMatrix = kCGDisplayStreamYCbCrMatrix_ITU_R_709_2;
    configuration_.showsCursor = options_.showCursor ? YES : NO;
    // 多留两个缓冲：保活要一直持有最后一帧，默认的 3 个会让采集偶尔等缓冲。
    configuration_.queueDepth = 5;

    SCContentFilter *filter = displayFilter(content, display, excludedWindows_);
    output_.owner = nullptr;
    output_ = [[GorcScreenStreamOutput alloc] init];
    output_.owner = this;
    stream_ = [[SCStream alloc] initWithFilter:filter configuration:configuration_ delegate:output_];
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
    publishState();
    log::info(kTag, "屏幕采集已开始（显示器 " + std::to_string(pixelWidth_) + "×" + std::to_string(pixelHeight_) + " @" +
                        std::to_string(refreshRate_) + " Hz → " + std::to_string(captureWidth_) + "×" +
                        std::to_string(captureHeight_) + "）");
    return GORC_OK;
}

// 重新开始之前保活照旧用最后一帧，对方看到的是停住的画面而不是断线。
void ScreenSource::keepCapturing() {
    const double now = CACurrentMediaTime();
    if (output_.lost) {
        if (now < nextReopen_) return;
        const bool reopened = openStream(displayId_) == GORC_OK;
        nextReopen_ = CACurrentMediaTime() + kReopenIntervalSeconds;
        if (!reopened) {
            output_.lost = YES;  // 失败时可能已经换成了新的输出对象
            return;
        }
        keyframeRequested_.store(true);
        if (!coversAll(excludedWindows_)) updateFilter();
        return;
    }
    if (now < nextDisplayCheck_) return;
    nextDisplayCheck_ = now + kDisplayCheckIntervalSeconds;
    // 本机锁屏等操作会直接关掉显示器，上面的“不自动熄灭”管不到。
    if (CGDisplayIsAsleep(displayId_)) session::wake();
}

// 调用方（Peer）持锁调用，且 stop 之前不会再调用：stop 在队列上同步排空，之前投递的块都执行完（检查 stopped_ 后返回）。
void ScreenSource::configure(const SenderOptions &options) {
    if (stopped_.load() || queue_ == nil) return;
    ScreenSource *self = this;
    const SenderOptions next = options;
    dispatch_async(queue_, ^{
      self->applyOptions(next);
    });
}

void ScreenSource::applyOptions(const SenderOptions &next) {
    if (stopped_.load()) return;
    const bool fpsChanged = next.fps != options_.fps;
    const bool bitrateChanged = next.bitrateKbps != options_.bitrateKbps;
    const bool cursorChanged = next.showCursor != options_.showCursor;
    options_.maxLongSide = next.maxLongSide;
    options_.fps = next.fps;
    options_.bitrateKbps = next.bitrateKbps;
    options_.showCursor = next.showCursor;
    int width = 0;
    int height = 0;
    fitSize(pixelWidth_, pixelHeight_, options_.maxLongSide, width, height);
    const bool resized = width != captureWidth_ || height != captureHeight_;
    if ((resized || fpsChanged || cursorChanged) && stream_ != nil) {
        captureWidth_ = width;
        captureHeight_ = height;
        configuration_.width = static_cast<size_t>(width);
        configuration_.height = static_cast<size_t>(height);
        configuration_.minimumFrameInterval = CMTimeMake(1, options_.fps);
        // 光标改由主控端本地绘制时不再画进画面（docs/04 §7 光标分离）；画面静止时下一次保活帧即不带光标。
        configuration_.showsCursor = options_.showCursor ? YES : NO;
        // 完成回调不引用 this：它可能在视频源释放之后才到。
        [stream_ updateConfiguration:configuration_
                   completionHandler:^(NSError *error) {
                     if (error != nil) {
                         log::warn(kTag, "更新屏幕采集配置失败（" + std::to_string(static_cast<long>(error.code)) + "）");
                     }
                   }];
    }
    if (encoder_) {
        if (fpsChanged) encoder_->setFrameRate(options_.fps);
        if (bitrateChanged) encoder_->setBitrate(options_.bitrateKbps);
    }
    publishState();
}

void ScreenSource::readGeometry(SCDisplay *display) {
    displayId_ = display.displayID;
    pixelWidth_ = static_cast<int>(display.width);
    pixelHeight_ = static_cast<int>(display.height);
    refreshRate_ = kDefaultRefreshRate;
    if (CGDisplayModeRef mode = CGDisplayCopyDisplayMode(display.displayID)) {
        pixelWidth_ = static_cast<int>(CGDisplayModeGetPixelWidth(mode));
        pixelHeight_ = static_cast<int>(CGDisplayModeGetPixelHeight(mode));
        // 部分内建屏报告 0（可变刷新率），按默认值处理。
        const long refresh = std::lround(CGDisplayModeGetRefreshRate(mode));
        if (refresh > 0) refreshRate_ = static_cast<int>(refresh);
        CGDisplayModeRelease(mode);
    }
}

// 先在调用线程上确认显示器存在（调用方要据此回 NOT_FOUND），真正的切换在采集队列上做。
int ScreenSource::selectDisplay(int64_t displayId) {
    const CGDirectDisplayID target = displayId == 0 ? CGMainDisplayID() : static_cast<CGDirectDisplayID>(displayId);
    if (displayId < 0 || displayId > UINT32_MAX || !isActiveDisplay(target)) return GORC_ERR_NOT_FOUND;
    if (stopped_.load() || queue_ == nil) return GORC_ERR_INVALID_STATE;
    ScreenSource *self = this;
    dispatch_async(queue_, ^{
      self->switchDisplay(target);
    });
    return GORC_OK;
}

/**
 * 在 queue_ 上调用：换内容过滤器与输出尺寸，等两次更新完成后下一帧编为关键帧（尺寸变了编码器随缓冲重建）。
 * 换之前的保活帧是旧显示器的画面，丢掉；新显示器的第一帧到达前不保活。
 */
void ScreenSource::switchDisplay(CGDirectDisplayID target) {
    if (stopped_.load() || stream_ == nil || target == displayId_) return;
    int result = GORC_OK;
    SCShareableContent *content = fetchShareableContent(result);
    SCDisplay *display = content != nil ? findDisplay(content, target) : nil;
    if (display == nil) {
        log::warn(kTag, "要切换的显示器已不可用");
        return;
    }
    readGeometry(display);
    fitSize(pixelWidth_, pixelHeight_, options_.maxLongSide, captureWidth_, captureHeight_);
    configuration_.width = static_cast<size_t>(captureWidth_);
    configuration_.height = static_cast<size_t>(captureHeight_);
    SCContentFilter *filter = displayFilter(content, display, excludedWindows_);
    SCStream *stream = stream_;
    SCStreamConfiguration *configuration = configuration_;
    const bool filtered = awaitStreamUpdate(^(void (^completion)(NSError *)) {
      [stream updateContentFilter:filter completionHandler:completion];
    });
    const bool configured = awaitStreamUpdate(^(void (^completion)(NSError *)) {
      [stream updateConfiguration:configuration completionHandler:completion];
    });
    if (!filtered || !configured) log::warn(kTag, "切换显示器时更新采集设置失败");
    if (lastBuffer_ != nullptr) {
        CVPixelBufferRelease(lastBuffer_);
        lastBuffer_ = nullptr;
    }
    keyframeRequested_.store(true);
    publishState();
    log::info(kTag, "改为采集显示器 " + std::to_string(pixelWidth_) + "×" + std::to_string(pixelHeight_) + " @" +
                        std::to_string(refreshRate_) + " Hz → " + std::to_string(captureWidth_) + "×" +
                        std::to_string(captureHeight_));
}

void ScreenSource::publishState() {
    std::lock_guard<std::mutex> lock(stateMutex_);
    state_.sourceWidth = pixelWidth_;
    state_.sourceHeight = pixelHeight_;
    state_.refreshRate = refreshRate_;
    state_.width = encoder_ ? encoder_->width() : captureWidth_;
    state_.height = encoder_ ? encoder_->height() : captureHeight_;
    state_.fps = options_.fps;
    state_.bitrateKbps = options_.bitrateKbps;
    state_.encoder = encoder_ ? encoder_->info() : CodecInfo{};
}

void ScreenSource::stop() {
    if (stopped_.exchange(true)) return;
    {
        std::lock_guard<std::mutex> lock(activeSourcesMutex);
        activeSources.erase(std::remove(activeSources.begin(), activeSources.end(), this), activeSources.end());
    }
    // 先停定时器并排空队列：重新开始采集时会换掉 stream_，要等它做完才能碰。
    if (queue_ != nil) {
        stopTimer(idleTimer_, queue_);
        idleTimer_ = nil;
    }
    if (stream_ != nil && started_) {
        dispatch_semaphore_t stoppedSignal = dispatch_semaphore_create(0);
        [stream_ stopCaptureWithCompletionHandler:^(NSError *) {
          dispatch_semaphore_signal(stoppedSignal);
        }];
        dispatch_semaphore_wait(stoppedSignal, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC));
    }
    if (queue_ != nil) {
        dispatch_sync(queue_, ^{
                      });
    }
    if (displayAwake_ != kIOPMNullAssertionID) {
        IOPMAssertionRelease(displayAwake_);
        displayAwake_ = kIOPMNullAssertionID;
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
        if (!createPipeline()) return GORC_ERR_INTERNAL;
        queue_ = dispatch_queue_create("com.go.rc.engine.test-pattern", DISPATCH_QUEUE_SERIAL);
        TestPatternSource *self = this;
        timer_ = startTimer(queue_, 1.0 / options_.fps, ^{
          self->onTick();
        });
        log::info(kTag, "合成测试画面已开始（" + std::to_string(width_) + "×" + std::to_string(height_) + "）");
        return GORC_OK;
    }

    void requestKeyframe() override { keyframeRequested_.store(true); }

    // 合成画面不随显示器变化；只检查显示器存在，会话层的切换流程（列表、选择、回报）在测试里照样走得通。
    int selectDisplay(int64_t displayId) override { return displayExists(displayId) ? GORC_OK : GORC_ERR_NOT_FOUND; }

    void configure(const SenderOptions &options) override {
        if (stopped_.load() || queue_ == nil) return;
        TestPatternSource *self = this;
        const SenderOptions next = options;
        dispatch_async(queue_, ^{
          self->applyOptions(next);
        });
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(stateMutex_);
        return state_;
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        if (queue_ != nil) stopTimer(timer_, queue_);
        timer_ = nil;
        if (encoder_) encoder_->stop();
        releasePool();
    }

private:
    /** 按当前参数建缓冲池与编码器（start 时在调用线程上，之后在 queue_ 上）。 */
    bool createPipeline() {
        fitSize(kTestPatternWidth, kTestPatternHeight, options_.maxLongSide, width_, height_);
        releasePool();
        if (encoder_) encoder_->stop();
        encoder_.reset();
        NSDictionary *attributes = @{
            (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
            (__bridge NSString *)kCVPixelBufferWidthKey : @(width_),
            (__bridge NSString *)kCVPixelBufferHeightKey : @(height_),
            (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
        };
        if (CVPixelBufferPoolCreate(kCFAllocatorDefault, nullptr, (__bridge CFDictionaryRef)attributes, &pool_) !=
            kCVReturnSuccess) {
            pool_ = nullptr;
            return false;
        }
        encoder_ = H264Encoder::create(width_, height_, options_.fps, options_.bitrateKbps, sink_);
        publishState();
        return encoder_ != nullptr;
    }

    void releasePool() {
        if (pool_ == nullptr) return;
        CVPixelBufferPoolRelease(pool_);
        pool_ = nullptr;
    }

    void applyOptions(const SenderOptions &next) {
        if (stopped_.load()) return;
        const bool fpsChanged = next.fps != options_.fps;
        const bool bitrateChanged = next.bitrateKbps != options_.bitrateKbps;
        options_.maxLongSide = next.maxLongSide;
        options_.fps = next.fps;
        options_.bitrateKbps = next.bitrateKbps;
        int width = 0;
        int height = 0;
        fitSize(kTestPatternWidth, kTestPatternHeight, options_.maxLongSide, width, height);
        if (width != width_ || height != height_) {
            if (!createPipeline()) log::warn(kTag, "按新尺寸重建合成画面失败");
        } else if (encoder_) {
            if (fpsChanged) encoder_->setFrameRate(options_.fps);
            if (bitrateChanged) encoder_->setBitrate(options_.bitrateKbps);
        }
        if (fpsChanged && timer_ != nil) {
            const auto interval = static_cast<uint64_t>(NSEC_PER_SEC / options_.fps);
            dispatch_source_set_timer(timer_, dispatch_time(DISPATCH_TIME_NOW, static_cast<int64_t>(interval)), interval,
                                      interval / 10);
        }
        publishState();
    }

    void publishState() {
        std::lock_guard<std::mutex> lock(stateMutex_);
        state_.sourceWidth = kTestPatternWidth;
        state_.sourceHeight = kTestPatternHeight;
        state_.refreshRate = kDefaultRefreshRate;
        state_.width = width_;
        state_.height = height_;
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
        state_.encoder = encoder_ ? encoder_->info() : CodecInfo{};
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

    // 亮度是随帧移动的斜条纹，色度固定：每帧都不同，编码器不会因为静止画面而省略内容。
    void onTick() {
        if (stopped_.load() || pool_ == nullptr || !encoder_) return;
        CVPixelBufferRef buffer = nullptr;
        if (CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool_, &buffer) != kCVReturnSuccess) return;
        CVPixelBufferLockBaseAddress(buffer, 0);
        auto *luma = static_cast<uint8_t *>(CVPixelBufferGetBaseAddressOfPlane(buffer, 0));
        const size_t lumaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0);
        for (int y = 0; y < height_; ++y) {
            uint8_t *row = luma + static_cast<size_t>(y) * lumaStride;
            // 只铺上面四分之一：整屏噪点的关键帧超过 1 MB，真实画面不会这么大。
            if (options_.source == GORC_VIDEO_SOURCE_TEST_NOISE && y < height_ / 4) {
                fillNoise(row, static_cast<size_t>(width_));
                continue;
            }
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

    SenderOptions options_;  // start 之后只在 queue_ 上读写
    EncodedFrameSink sink_;
    std::unique_ptr<H264Encoder> encoder_;
    CVPixelBufferPoolRef pool_ = nullptr;
    dispatch_queue_t queue_ = nil;
    dispatch_source_t timer_ = nil;
    int width_ = 0;
    int height_ = 0;
    uint64_t frameIndex_ = 0;
    uint64_t noise_ = 0x9E3779B97F4A7C15;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
    std::mutex stateMutex_;
    SenderState state_;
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
    // 用户在菜单栏里点了“停止共享”：照他的意思停下，不重新开始。
    const bool byUser = error.code == SCStreamErrorUserStopped;
    gorc::log::warn("video", (byUser ? "用户停止了屏幕共享（" : "屏幕采集意外停止，将重新开始（") +
                                 std::to_string(static_cast<long>(error.code)) + "）");
    if (!byUser) self.lost = YES;
}

@end

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    @autoreleasepool {
        if (options.source == GORC_VIDEO_SOURCE_TEST_PATTERN || options.source == GORC_VIDEO_SOURCE_TEST_NOISE) {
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
