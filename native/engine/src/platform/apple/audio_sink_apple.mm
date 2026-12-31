// macOS 与 iOS 的声音播放（ADR-045）：音频单元按声卡的节奏来要数据。
// macOS 用“默认输出”，用户换了输出设备系统自己跟过去；iOS 用 RemoteIO，另外要打开音频会话，来电打断后重新开始。
#import <AudioToolbox/AudioToolbox.h>
#import <TargetConditionals.h>
#if TARGET_OS_IPHONE
#import <AVFAudio/AVFAudio.h>
#endif

#include <algorithm>
#include <string>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "util/log.hpp"

namespace gorc::audio {
namespace {

constexpr const char *kTag = "audio";

class AppleSink final : public AudioSink {
public:
    explicit AppleSink(RenderCallback render) : render_(std::move(render)) {}

    ~AppleSink() override {
#if TARGET_OS_IPHONE
        if (interruption_ != nil) [[NSNotificationCenter defaultCenter] removeObserver:interruption_];
#endif
        if (unit_ != nullptr) {
            // 返回后不再有回调。
            AudioOutputUnitStop(unit_);
            AudioUnitUninitialize(unit_);
            AudioComponentInstanceDispose(unit_);
        }
#if TARGET_OS_IPHONE
        // 让被我们压低、暂停的别的应用恢复。
        [[AVAudioSession sharedInstance] setActive:NO withOptions:AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation error:nil];
#endif
    }

    int start() {
#if TARGET_OS_IPHONE
        AVAudioSession *session = [AVAudioSession sharedInstance];
        // 与别的应用混着放：看远程画面时不打断本机正在听的音乐。
        [session setCategory:AVAudioSessionCategoryPlayback withOptions:AVAudioSessionCategoryOptionMixWithOthers error:nil];
        [session setPreferredIOBufferDuration:0.01 error:nil];
        if (![session setActive:YES error:nil]) return GORC_ERR_UNAVAILABLE;
#endif
        AudioComponentDescription description{};
        description.componentType = kAudioUnitType_Output;
#if TARGET_OS_IPHONE
        description.componentSubType = kAudioUnitSubType_RemoteIO;
#else
        description.componentSubType = kAudioUnitSubType_DefaultOutput;
#endif
        description.componentManufacturer = kAudioUnitManufacturer_Apple;
        AudioComponent component = AudioComponentFindNext(nullptr, &description);
        if (component == nullptr || AudioComponentInstanceNew(component, &unit_) != noErr) return GORC_ERR_UNAVAILABLE;

        AudioStreamBasicDescription format{};
        format.mSampleRate = kSampleRate;
        format.mFormatID = kAudioFormatLinearPCM;
        format.mFormatFlags = kAudioFormatFlagsNativeFloatPacked;
        format.mBitsPerChannel = 32;
        format.mChannelsPerFrame = kChannels;
        format.mFramesPerPacket = 1;
        format.mBytesPerFrame = kChannels * sizeof(float);
        format.mBytesPerPacket = format.mBytesPerFrame;
        AURenderCallbackStruct callback{&AppleSink::onRender, this};
        if (AudioUnitSetProperty(unit_, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Input, 0, &format, sizeof format) != noErr ||
            AudioUnitSetProperty(unit_, kAudioUnitProperty_SetRenderCallback, kAudioUnitScope_Input, 0, &callback, sizeof callback) != noErr) {
            return GORC_ERR_INTERNAL;
        }
        OSStatus status = AudioUnitInitialize(unit_);
        if (status == noErr) status = AudioOutputUnitStart(unit_);
        if (status != noErr) {
            log::warn(kTag, "打不开声音输出（" + std::to_string(status) + "）");
            return GORC_ERR_UNAVAILABLE;
        }
#if TARGET_OS_IPHONE
        AudioUnit unit = unit_;
        interruption_ = [[NSNotificationCenter defaultCenter]
            addObserverForName:AVAudioSessionInterruptionNotification
                        object:session
                         queue:[NSOperationQueue mainQueue]
                    usingBlock:^(NSNotification *note) {
                        const auto type = [note.userInfo[AVAudioSessionInterruptionTypeKey] unsignedIntegerValue];
                        if (type != AVAudioSessionInterruptionTypeEnded) return;
                        [[AVAudioSession sharedInstance] setActive:YES error:nil];
                        AudioOutputUnitStart(unit);
                    }];
#endif
        return GORC_OK;
    }

private:
    static OSStatus onRender(void *self, AudioUnitRenderActionFlags *, const AudioTimeStamp *, UInt32, UInt32 frames, AudioBufferList *data) {
        auto *out = static_cast<float *>(data->mBuffers[0].mData);
        const size_t room = data->mBuffers[0].mDataByteSize / (kChannels * sizeof(float));
        static_cast<AppleSink *>(self)->render_(out, std::min<size_t>(frames, room));
        return noErr;
    }

    RenderCallback render_;
    AudioUnit unit_ = nullptr;
#if TARGET_OS_IPHONE
    id<NSObject> interruption_ = nil;
#endif
};

}  // namespace

int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out) {
    @autoreleasepool {
        auto sink = std::make_unique<AppleSink>(std::move(render));
        const int result = sink->start();
        if (result == GORC_OK) out = std::move(sink);
        return result;
    }
}

}  // namespace gorc::audio
