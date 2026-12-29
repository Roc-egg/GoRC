// VideoToolbox H.264 编码（docs/04 §5 的 Apple 一栏）：实时模式、禁止 B 帧、只在需要时出关键帧，
// 输出由 AVCC（长度前缀）改写为 Annex-B，关键帧前补上 SPS/PPS，接收端随时可以从关键帧起播。
#include "platform/apple/h264_encoder_apple.hpp"

#import <Foundation/Foundation.h>

#include <algorithm>
#include <string>
#include <vector>

#include "util/log.hpp"

namespace gorc::video::apple {
namespace {

constexpr const char *kTag = "video";
const std::byte kStartCode[] = {std::byte{0}, std::byte{0}, std::byte{0}, std::byte{1}};

void appendNal(std::vector<std::byte> &out, const uint8_t *data, size_t size) {
    out.insert(out.end(), std::begin(kStartCode), std::end(kStartCode));
    const auto *bytes = reinterpret_cast<const std::byte *>(data);
    out.insert(out.end(), bytes, bytes + size);
}

// 可选属性设置失败只记调试日志：不同系统版本、软硬件编码器支持的键不同，缺一个不影响出画面。
void setProperty(VTCompressionSessionRef session, CFStringRef key, CFTypeRef value) {
    const OSStatus status = VTSessionSetProperty(session, key, value);
    if (status != noErr && log::enabled(log::Level::Debug)) {
        log::debug(kTag, std::string("编码器不支持属性 ") + [(__bridge NSString *)key UTF8String] + "（" +
                             std::to_string(status) + "）");
    }
}

VTCompressionSessionRef createSession(int width, int height, bool lowLatency, VTCompressionOutputCallback callback,
                                      void *refcon) {
    NSMutableDictionary *specification = [NSMutableDictionary dictionary];
#if TARGET_OS_OSX
    // iOS 上总是硬件编码，这个键 17.4 才有。
    specification[(__bridge NSString *)kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder] = @YES;
#endif
    if (lowLatency) {
        // WWDC21 的低延迟码控：逐帧控制码率、不排队，专为实时通话 / 投屏设计（macOS 11.3+）。
        specification[(__bridge NSString *)kVTVideoEncoderSpecification_EnableLowLatencyRateControl] = @YES;
    }
    VTCompressionSessionRef session = nullptr;
    const OSStatus status =
        VTCompressionSessionCreate(kCFAllocatorDefault, width, height, kCMVideoCodecType_H264,
                                   (__bridge CFDictionaryRef)specification, nullptr, kCFAllocatorDefault, callback,
                                   refcon, &session);
    if (status != noErr) {
        log::warn(kTag, std::string("创建 H.264 编码会话失败（") + (lowLatency ? "低延迟" : "普通") + "模式，" +
                            std::to_string(status) + "）");
        return nullptr;
    }
    return session;
}

CodecInfo describeEncoder([[maybe_unused]] VTCompressionSessionRef session, [[maybe_unused]] bool lowLatency) {
#if TARGET_OS_OSX
    // 低延迟码控只有硬件编码器提供（WWDC21），这种会话也不回答下面这个属性。
    if (lowLatency) return {CodecKind::Hardware, "VideoToolbox"};
    CFTypeRef hardware = nullptr;
    const OSStatus status = VTSessionCopyProperty(session, kVTCompressionPropertyKey_UsingHardwareAcceleratedVideoEncoder,
                                                  kCFAllocatorDefault, &hardware);
    CodecInfo info{CodecKind::Unknown, "VideoToolbox"};
    if (status == noErr && hardware != nullptr) {
        info.kind = CFEqual(hardware, kCFBooleanTrue) ? CodecKind::Hardware : CodecKind::Software;
    }
    if (hardware != nullptr) CFRelease(hardware);
    return info;
#elif TARGET_OS_SIMULATOR
    return {CodecKind::Software, "VideoToolbox"};
#else
    return {CodecKind::Hardware, "VideoToolbox"};  // iOS 真机只有硬件编码器
#endif
}

}  // namespace

H264Encoder::H264Encoder(EncodedFrameSink sink) : sink_(std::move(sink)) {}

H264Encoder::~H264Encoder() { stop(); }

std::unique_ptr<H264Encoder> H264Encoder::create(int width, int height, int fps, int bitrateKbps,
                                                 EncodedFrameSink sink) {
    auto encoder = std::make_unique<H264Encoder>(std::move(sink));
    VTCompressionSessionRef session = createSession(width, height, true, &H264Encoder::outputCallback, encoder.get());
    // 没有硬件编码器的环境（虚拟机、部分 CI）退回普通模式，保证至少能出画面。
    const bool lowLatency = session != nullptr;
    if (session == nullptr) session = createSession(width, height, false, &H264Encoder::outputCallback, encoder.get());
    if (session == nullptr) return nullptr;
    encoder->session_ = session;
    encoder->width_ = width;
    encoder->height_ = height;

    setProperty(session, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue);
    // B 帧至少增加一帧延迟（docs/04 §5）。
    setProperty(session, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
    setProperty(session, kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel);
    encoder->setFrameRate(fps);
    encoder->setBitrate(bitrateKbps);
    // GOP 无限长：只在开始、PLI 与显式请求时出 IDR，避免周期性码率尖峰。
    setProperty(session, kVTCompressionPropertyKey_MaxKeyFrameInterval, (__bridge CFTypeRef) @(fps * 3600));
    setProperty(session, kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, (__bridge CFTypeRef) @3600);
    VTCompressionSessionPrepareToEncodeFrames(session);
    encoder->info_ = describeEncoder(session, lowLatency);
    log::info(kTag, "H.264 编码器已创建（" + std::to_string(width) + "×" + std::to_string(height) + "，" +
                        std::to_string(fps) + " fps，" + std::to_string(bitrateKbps) + " kbps）");
    return encoder;
}

void H264Encoder::encode(CVPixelBufferRef buffer, double timestampSeconds, bool forceKeyframe) {
    if (stopped_.load() || session_ == nullptr || buffer == nullptr) return;
    NSDictionary *options = forceKeyframe ? @{(__bridge NSString *)kVTEncodeFrameOptionKey_ForceKeyFrame : @YES} : nil;
    const CMTime pts = CMTimeMakeWithSeconds(timestampSeconds, 1000000);
    const OSStatus status = VTCompressionSessionEncodeFrame(session_, buffer, pts, kCMTimeInvalid,
                                                            (__bridge CFDictionaryRef)options, nullptr, nullptr);
    if (status != noErr && !loggedFailure_.exchange(true)) {
        log::warn(kTag, "提交编码失败（" + std::to_string(status) + "），后续同类错误不再记录");
    }
}

void H264Encoder::setBitrate(int bitrateKbps) {
    if (stopped_.load() || session_ == nullptr) return;
    const int bitsPerSecond = bitrateKbps * 1000;
    setProperty(session_, kVTCompressionPropertyKey_AverageBitRate, (__bridge CFTypeRef) @(bitsPerSecond));
    // 单帧上限约 1.5 倍平均码率：不让单个大帧在链路上排队太久（VBV ≈ 1 帧，docs/04 §5）。
    setProperty(session_, kVTCompressionPropertyKey_DataRateLimits,
                (__bridge CFTypeRef) @[ @(bitsPerSecond / 8 * 3 / 2), @1 ]);
}

void H264Encoder::flush() {
    if (session_ != nullptr) VTCompressionSessionCompleteFrames(session_, kCMTimeInvalid);
}

void H264Encoder::setFrameRate(int fps) {
    if (stopped_.load() || session_ == nullptr) return;
    setProperty(session_, kVTCompressionPropertyKey_ExpectedFrameRate, (__bridge CFTypeRef) @(fps));
}

void H264Encoder::stop() {
    if (stopped_.exchange(true) || session_ == nullptr) return;
    // 先置位再收尾：CompleteFrames 期间吐出的帧在回调里被丢弃，stop 返回后不再调用 sink。
    VTCompressionSessionCompleteFrames(session_, kCMTimeInvalid);
    VTCompressionSessionInvalidate(session_);
    CFRelease(session_);
    session_ = nullptr;
}

void H264Encoder::outputCallback(void *refcon, void *, OSStatus status, VTEncodeInfoFlags flags,
                                 CMSampleBufferRef sample) {
    static_cast<H264Encoder *>(refcon)->handleOutput(status, flags, sample);
}

void H264Encoder::handleOutput(OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sample) {
    if (stopped_.load()) return;
    if (status != noErr || sample == nullptr || (flags & kVTEncodeInfo_FrameDropped) != 0) return;
    if (!CMSampleBufferDataIsReady(sample)) return;

    bool keyframe = true;
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, false);
    if (attachments != nullptr && CFArrayGetCount(attachments) > 0) {
        auto dictionary = static_cast<CFDictionaryRef>(CFArrayGetValueAtIndex(attachments, 0));
        CFBooleanRef notSync = nullptr;
        if (CFDictionaryGetValueIfPresent(dictionary, kCMSampleAttachmentKey_NotSync,
                                          reinterpret_cast<const void **>(&notSync))) {
            keyframe = notSync == nullptr || !CFBooleanGetValue(notSync);
        }
    }

    CMFormatDescriptionRef format = CMSampleBufferGetFormatDescription(sample);
    size_t parameterSetCount = 0;
    int lengthSize = 4;
    if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, 0, nullptr, nullptr, &parameterSetCount,
                                                           &lengthSize) != noErr) {
        return;
    }
    std::vector<std::byte> frame;
    CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
    const size_t total = CMBlockBufferGetDataLength(block);
    frame.reserve(total + 128);
    if (keyframe) {
        for (size_t i = 0; i < parameterSetCount; ++i) {
            const uint8_t *parameterSet = nullptr;
            size_t size = 0;
            if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, i, &parameterSet, &size, nullptr, nullptr) ==
                noErr) {
                appendNal(frame, parameterSet, size);
            }
        }
    }

    // 码流一般是连续内存；不连续时整体拷贝一次。
    std::vector<uint8_t> copy;
    char *data = nullptr;
    size_t contiguous = 0;
    if (CMBlockBufferGetDataPointer(block, 0, &contiguous, nullptr, &data) != kCMBlockBufferNoErr ||
        contiguous < total) {
        copy.resize(total);
        if (CMBlockBufferCopyDataBytes(block, 0, total, copy.data()) != kCMBlockBufferNoErr) return;
        data = reinterpret_cast<char *>(copy.data());
    }
    const auto *bytes = reinterpret_cast<const uint8_t *>(data);
    size_t offset = 0;
    while (offset + static_cast<size_t>(lengthSize) <= total) {
        uint32_t naluLength = 0;
        for (int i = 0; i < lengthSize; ++i) naluLength = (naluLength << 8) | bytes[offset + static_cast<size_t>(i)];
        offset += static_cast<size_t>(lengthSize);
        if (naluLength == 0 || offset + naluLength > total) break;
        appendNal(frame, bytes + offset, naluLength);
        offset += naluLength;
    }
    if (frame.empty()) return;
    const CMTime pts = CMSampleBufferGetPresentationTimeStamp(sample);
    sink_(std::move(frame), CMTimeGetSeconds(pts), keyframe);
}

}  // namespace gorc::video::apple
