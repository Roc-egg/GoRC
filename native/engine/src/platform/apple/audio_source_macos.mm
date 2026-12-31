// macOS 13 起：用 ScreenCaptureKit 采集系统正在播放的声音（ADR-045）。与画面分开，单独一条采集流：
// 声音可以在会话中随时开关，切换显示器、重建画面的采集时声音也不会断。
// 需要的权限与录屏是同一个；不含本进程的声音，两台 Mac 互相控制时不会来回放大。
#import <CoreGraphics/CoreGraphics.h>
#import <CoreMedia/CoreMedia.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>

#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace {

constexpr const char *kTag = "audio";
constexpr int64_t kStartTimeoutSeconds = 5;
constexpr double kRestartSeconds = 2.0;

}  // namespace

API_AVAILABLE(macos(13.0))
@interface GorcAudioCapture : NSObject <SCStreamOutput, SCStreamDelegate>
- (instancetype)initWithCallback:(gorc::audio::CaptureCallback)callback;
/** result 为 GORC_OK 或错误码。 */
- (void)startThen:(void (^)(int result))completion;
- (void)shutdown;
@end

@implementation GorcAudioCapture {
    gorc::audio::CaptureCallback _callback;
    dispatch_queue_t _queue;  // 采集回调与下面的状态都在它上面
    SCStream *_stream;
    BOOL _closed;
    std::vector<float> _interleaved;
}

- (instancetype)initWithCallback:(gorc::audio::CaptureCallback)callback {
    self = [super init];
    if (self) {
        _callback = std::move(callback);
        _queue = dispatch_queue_create("com.go.rc.audio-capture", DISPATCH_QUEUE_SERIAL);
    }
    return self;
}

- (void)startThen:(void (^)(int))completion {
    [SCShareableContent getShareableContentExcludingDesktopWindows:NO
                                               onScreenWindowsOnly:YES
                                                 completionHandler:^(SCShareableContent *content, NSError *error) {
                                                     dispatch_async(self->_queue, ^{
                                                         if (error != nil) {
                                                             completion([self failed:@"枚举显示器" error:error]);
                                                             return;
                                                         }
                                                         [self openWith:content.displays.firstObject then:completion];
                                                     });
                                                 }];
}

/** 记下原因并换成引擎的错误码。 */
- (int)failed:(NSString *)step error:(NSError *)error {
    gorc::log::warn(kTag, std::string("声音采集没有启动：") + step.UTF8String + "（" + std::to_string(error.code) + "）");
    return error.code == SCStreamErrorUserDeclined ? GORC_ERR_PERMISSION_DENIED : GORC_ERR_UNAVAILABLE;
}

- (void)openWith:(SCDisplay *)display then:(void (^)(int))completion {
    if (_closed || display == nil) {
        // 显示器熄灭着：点亮以后（画面的采集会去点亮它）再试就有了。
        if (!_closed) gorc::log::warn(kTag, "声音采集没有启动：没有亮着的显示器");
        completion(GORC_ERR_UNAVAILABLE);
        return;
    }
    // 只要声音，但采集流离不开一块显示器：画面设成最小、一秒一帧，收到就丢。
    SCStreamConfiguration *configuration = [[SCStreamConfiguration alloc] init];
    configuration.width = 2;
    configuration.height = 2;
    configuration.minimumFrameInterval = CMTimeMake(1, 1);
    configuration.capturesAudio = YES;
    configuration.excludesCurrentProcessAudio = YES;
    configuration.sampleRate = gorc::audio::kSampleRate;
    configuration.channelCount = gorc::audio::kChannels;
    SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:display excludingWindows:@[]];
    SCStream *stream = [[SCStream alloc] initWithFilter:filter configuration:configuration delegate:self];
    NSError *error = nil;
    if (![stream addStreamOutput:self type:SCStreamOutputTypeAudio sampleHandlerQueue:_queue error:&error] ||
        ![stream addStreamOutput:self type:SCStreamOutputTypeScreen sampleHandlerQueue:_queue error:&error]) {
        completion([self failed:@"接上采集流" error:error]);
        return;
    }
    _stream = stream;
    [stream startCaptureWithCompletionHandler:^(NSError *failure) {
        completion(failure == nil ? GORC_OK : [self failed:@"开始采集" error:failure]);
    }];
}

- (void)shutdown {
    // 等正在进行的回调结束；之后不再调用 _callback。
    dispatch_sync(_queue, ^{
        self->_closed = YES;
        self->_callback = nullptr;
        [self->_stream stopCaptureWithCompletionHandler:nil];
        self->_stream = nil;
    });
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    // 显示器熄灭、拔掉时系统会停掉采集流：隔一会儿重新开。
    dispatch_async(_queue, ^{
        if (self->_closed || self->_stream != stream) return;
        self->_stream = nil;
        gorc::log::warn(kTag, "声音采集被系统停止（" + std::to_string(error.code) + "），稍后重试");
        [self restartLater];
    });
}

- (void)restartLater {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, static_cast<int64_t>(kRestartSeconds * NSEC_PER_SEC)), _queue, ^{
        if (self->_closed || self->_stream != nil) return;
        [self startThen:^(int result) {
            if (result == GORC_OK) return;
            dispatch_async(self->_queue, ^{
                self->_stream = nil;
                if (!self->_closed) [self restartLater];
            });
        }];
    });
}

- (void)stream:(SCStream *)stream didOutputSampleBuffer:(CMSampleBufferRef)buffer ofType:(SCStreamOutputType)type {
    if (type != SCStreamOutputTypeAudio || !_callback || !CMSampleBufferIsValid(buffer)) return;
    const auto frames = static_cast<size_t>(CMSampleBufferGetNumSamples(buffer));
    const AudioStreamBasicDescription *format =
        CMAudioFormatDescriptionGetStreamBasicDescription(CMSampleBufferGetFormatDescription(buffer));
    if (frames == 0 || format == nullptr || format->mBitsPerChannel != 32 || (format->mFormatFlags & kAudioFormatFlagIsFloat) == 0) return;

    // 通常是左右声道各一块。
    struct {
        AudioBufferList list;
        AudioBuffer more[gorc::audio::kChannels - 1];
    } storage;
    CMBlockBufferRef block = nullptr;
    if (CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(buffer, nullptr, &storage.list, sizeof storage, nullptr, nullptr, 0,
                                                                &block) != noErr) {
        return;
    }
    const int64_t captured = gorc::clock::nowMicros() - static_cast<int64_t>(frames) * 1'000'000 / gorc::audio::kSampleRate;
    const AudioBuffer *buffers = storage.list.mBuffers;
    if (storage.list.mNumberBuffers == 1 && buffers[0].mNumberChannels == gorc::audio::kChannels) {
        _callback(static_cast<const float *>(buffers[0].mData), std::min<size_t>(frames, buffers[0].mDataByteSize / 8), captured);
    } else {
        _interleaved.resize(frames * gorc::audio::kChannels);
        for (size_t channel = 0; channel < gorc::audio::kChannels; ++channel) {
            const AudioBuffer &source = buffers[std::min<size_t>(channel, storage.list.mNumberBuffers - 1)];
            const auto *samples = static_cast<const float *>(source.mData);
            const size_t available = std::min<size_t>(frames, source.mDataByteSize / sizeof(float));
            for (size_t i = 0; i < frames; ++i) _interleaved[i * gorc::audio::kChannels + channel] = i < available ? samples[i] : 0.0f;
        }
        _callback(_interleaved.data(), frames, captured);
    }
    if (block != nullptr) CFRelease(block);
}

@end

namespace gorc::audio {
namespace {

class API_AVAILABLE(macos(13.0)) MacSource final : public AudioSource {
public:
    explicit MacSource(GorcAudioCapture *capture) : capture_(capture) {}
    ~MacSource() override { [capture_ shutdown]; }

private:
    GorcAudioCapture *capture_;
};

}  // namespace

bool captureSupported() {
    if (@available(macOS 13.0, *)) return true;
    return false;
}

int startCapture(CaptureCallback onAudio, std::unique_ptr<AudioSource> &out) {
    if (@available(macOS 13.0, *)) {
        if (!CGPreflightScreenCaptureAccess()) return GORC_ERR_PERMISSION_DENIED;
        @autoreleasepool {
            GorcAudioCapture *capture = [[GorcAudioCapture alloc] initWithCallback:std::move(onAudio)];
            dispatch_semaphore_t done = dispatch_semaphore_create(0);
            __block int result = GORC_ERR_TIMEOUT;
            [capture startThen:^(int code) {
                result = code;
                dispatch_semaphore_signal(done);
            }];
            const bool finished = dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, kStartTimeoutSeconds * NSEC_PER_SEC)) == 0;
            if (!finished || result != GORC_OK) {
                [capture shutdown];
                return finished ? result : GORC_ERR_UNAVAILABLE;
            }
            out = std::make_unique<MacSource>(capture);
            return GORC_OK;
        }
    }
    return GORC_ERR_NOT_SUPPORTED;
}

}  // namespace gorc::audio
