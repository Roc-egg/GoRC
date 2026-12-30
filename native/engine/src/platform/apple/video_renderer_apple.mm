// macOS / iOS 视频接收（docs/04 §6、§8）：组好的 Annex-B 帧 → VTDecompressionSession 硬件解码 → AVSampleBufferDisplayLayer。
// iOS 主控端（B8）与 macOS 共用：渲染目标都是调用方给的 CALayer（iOS 为画面视图自己的图层）。差别只在 iOS 的 CALayer
// 没有 autoresizingMask——子图层跟随父图层尺寸由画面视图在 layoutSubviews 里调整（shared 的 RemoteVideoSurface.ios）。
//
// - 解码在专用串行队列上进行（docs/02 §4.3 的接收/解码线程），网络线程只入队，不被解码耗时拖住。
// - 不设抖动缓冲：解码完立即以 DisplayImmediately 送显示图层；积压时每帧都解码（P 帧依赖），图层只显示最新的。
// - 从关键帧起播：没有参数集或等待关键帧期间的帧直接丢弃并请求关键帧（PLI，间隔 ≥ 300 ms），不显示花屏。
// - 渲染目标是调用方给的 CALayer；引擎在其中加一个铺满且随之缩放的子图层。图层增删在主线程上异步完成。
#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import <VideoToolbox/VideoToolbox.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::apple {
namespace {

constexpr const char *kTag = "video";
constexpr double kKeyframeRequestInterval = 0.3;

using Nal = NalUnit;

/** 显示图层与最近一帧；块里按值捕获 shared_ptr，渲染器释放后块仍可安全执行。 */
struct LayerState {
    std::mutex mutex;
    AVSampleBufferDisplayLayer *displayLayer = nil;  // 解码队列读取，主线程写入
    /** 换图层后先补上它：对方画面静止时不会再来新的帧，切回标签（ADR-042）就会一直黑着。解码队列写入，主线程读取。 */
    CMSampleBufferRef last = nullptr;

    ~LayerState() {
        if (last != nullptr) CFRelease(last);
    }
};

}  // namespace

class AppleVideoRenderer final : public VideoRenderer {
public:
    AppleVideoRenderer(std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters)
        : requestKeyframe_(std::move(requestKeyframe)),
          counters_(std::move(counters)),
          layers_(std::make_shared<LayerState>()),
          queue_(dispatch_queue_create("com.go.rc.engine.video-decode", DISPATCH_QUEUE_SERIAL)) {}

    ~AppleVideoRenderer() override { stop(); }

    void submit(std::vector<std::byte> &&frame, int64_t captureMicros) override {
        if (stopped_.load()) return;
        auto shared = std::make_shared<std::vector<std::byte>>(std::move(frame));
        AppleVideoRenderer *self = this;
        dispatch_async(queue_, ^{
          if (!self->stopped_.load()) self->decode(*shared, captureMicros);
        });
    }

    void setRenderTarget(void *target) override {
        if (stopped_.load()) return;
        // 同一目标重复设置（会话层与画面组件各确认一次）时不重建显示图层，否则要等下一个关键帧才有画面。
        // 调用方（Peer 的视频接收入口）已串行，不用另加锁。
        if (target == target_) return;
        target_ = target;
        if (target != nullptr) everHadTarget_ = true;
        CALayer *parent = (__bridge CALayer *)target;
        std::shared_ptr<LayerState> layers = layers_;
        dispatch_async(dispatch_get_main_queue(), ^{
          replaceDisplayLayer(layers, parent);
        });
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        // 排空解码队列：之后不会再解码，也不会再调用 requestKeyframe_。
        dispatch_sync(queue_, ^{
          invalidateSession();
        });
        if (everHadTarget_) {
            std::shared_ptr<LayerState> layers = layers_;
            dispatch_async(dispatch_get_main_queue(), ^{
              replaceDisplayLayer(layers, nil);
            });
        }
    }

private:
    static void replaceDisplayLayer(const std::shared_ptr<LayerState> &layers, CALayer *parent) {
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        AVSampleBufferDisplayLayer *previous = nil;
        {
            std::lock_guard<std::mutex> lock(layers->mutex);
            previous = layers->displayLayer;
            layers->displayLayer = nil;
        }
        [previous removeFromSuperlayer];
        if (parent != nil) {
            AVSampleBufferDisplayLayer *displayLayer = [[AVSampleBufferDisplayLayer alloc] init];
            displayLayer.videoGravity = AVLayerVideoGravityResizeAspect;
            CGColorRef black = CGColorCreateSRGB(0, 0, 0, 1);
            displayLayer.backgroundColor = black;
            CGColorRelease(black);
            displayLayer.frame = parent.bounds;
#if TARGET_OS_OSX
            // 跟随父图层（JAWT 的组件图层）缩放，窗口大小变化时不用再通知引擎。
            displayLayer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
#endif
            [parent addSublayer:displayLayer];
            // 在锁里补：否则解码队列刚送进去的新帧会被这张旧的盖掉。
            std::lock_guard<std::mutex> lock(layers->mutex);
            if (layers->last != nullptr) [displayLayer enqueueSampleBuffer:layers->last];
            layers->displayLayer = displayLayer;
        }
        [CATransaction commit];
        if (parent != nil && log::enabled(log::Level::Debug)) {
            log::debug(kTag, "显示图层已挂到渲染目标（" + std::to_string(static_cast<int>(parent.bounds.size.width)) + "×" +
                                 std::to_string(static_cast<int>(parent.bounds.size.height)) + "）");
        }
    }

    void requestKeyframeThrottled() {
        const double now = CACurrentMediaTime();
        if (now - lastKeyframeRequest_ < kKeyframeRequestInterval) return;
        lastKeyframeRequest_ = now;
        requestKeyframe_();
    }

    void drop() {
        counters_->framesDropped.fetch_add(1, std::memory_order_relaxed);
        requestKeyframeThrottled();
    }

    // 以下在解码队列上执行。
    // 同步解码（DecodeFrame 的 flags 为 0）：返回时解出的帧已在回调里送进显示图层，此刻即“呈现”时刻（docs/04 §11）。
    void decode(const std::vector<std::byte> &frame, int64_t captureMicros) {
        const auto nals = splitAnnexB(reinterpret_cast<const uint8_t *>(frame.data()), frame.size());
        const Nal *sps = nullptr;
        const Nal *pps = nullptr;
        bool hasIdr = false;
        size_t sliceBytes = 0;
        for (const Nal &nal : nals) {
            switch (nal.type()) {
                case kNalSps:
                    sps = &nal;
                    break;
                case kNalPps:
                    pps = &nal;
                    break;
                case kNalAud:
                    break;
                default:
                    if (nal.type() == kNalIdr) hasIdr = true;
                    sliceBytes += 4 + nal.size;
            }
        }
        if (sps != nullptr && pps != nullptr && !updateParameterSets(*sps, *pps)) return drop();
        if (session_ == nullptr || sliceBytes == 0) return drop();
        if (waitingForKeyframe_ && !hasIdr) return drop();

        // VideoToolbox 只收 AVCC：每个 NAL 前面是 4 字节大端长度。参数集已在格式描述里。
        CMBlockBufferRef block = nullptr;
        if (CMBlockBufferCreateWithMemoryBlock(kCFAllocatorDefault, nullptr, sliceBytes, kCFAllocatorDefault, nullptr, 0,
                                               sliceBytes, kCMBlockBufferAssureMemoryNowFlag,
                                               &block) != kCMBlockBufferNoErr) {
            return drop();
        }
        size_t offset = 0;
        for (const Nal &nal : nals) {
            const uint8_t type = nal.type();
            if (type == kNalSps || type == kNalPps || type == kNalAud) continue;
            const uint8_t length[4] = {static_cast<uint8_t>(nal.size >> 24), static_cast<uint8_t>(nal.size >> 16),
                                       static_cast<uint8_t>(nal.size >> 8), static_cast<uint8_t>(nal.size)};
            CMBlockBufferReplaceDataBytes(length, block, offset, 4);
            CMBlockBufferReplaceDataBytes(nal.data, block, offset + 4, nal.size);
            offset += 4 + nal.size;
        }
        CMSampleBufferRef sample = nullptr;
        const size_t sampleSize = sliceBytes;
        const OSStatus created = CMSampleBufferCreateReady(kCFAllocatorDefault, block, format_, 1, 0, nullptr, 1,
                                                           &sampleSize, &sample);
        CFRelease(block);
        if (created != noErr) return drop();

        VTDecodeInfoFlags infoFlags = 0;
        decodeFailed_ = false;
        const OSStatus status = VTDecompressionSessionDecodeFrame(session_, sample, 0, nullptr, &infoFlags);
        CFRelease(sample);
        if (status == kVTInvalidSessionErr) {
            // 系统休眠、显卡切换后会话失效：重建，等下一个关键帧。
            log::warn(kTag, "解码会话失效，等待关键帧后重建");
            invalidateSession();
            return drop();
        }
        if (status != noErr || decodeFailed_) {
            if (!waitingForKeyframe_) log::warn(kTag, "解码失败（" + std::to_string(status) + "），等待关键帧");
            waitingForKeyframe_ = true;
            return drop();
        }
        if (hasIdr) waitingForKeyframe_ = false;
        counters_->latency.record(captureMicros);
    }

    bool updateParameterSets(const Nal &sps, const Nal &pps) {
        std::vector<uint8_t> newSps(sps.data, sps.data + sps.size);
        std::vector<uint8_t> newPps(pps.data, pps.data + pps.size);
        if (session_ != nullptr && newSps == sps_ && newPps == pps_) return true;
        invalidateSession();
        const uint8_t *parameterSets[] = {newSps.data(), newPps.data()};
        const size_t sizes[] = {newSps.size(), newPps.size()};
        CMVideoFormatDescriptionRef format = nullptr;
        if (CMVideoFormatDescriptionCreateFromH264ParameterSets(kCFAllocatorDefault, 2, parameterSets, sizes, 4,
                                                                &format) != noErr) {
            log::warn(kTag, "无法解析 SPS/PPS");
            return false;
        }
#if TARGET_OS_OSX
        NSDictionary *decoderSpecification = @{
            (__bridge NSString *)kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder : @YES,
        };
#else
        // iOS 总是用硬件解码器，没有这个选项。
        NSDictionary *decoderSpecification = @{};
#endif
        // NV12 + IOSurface：显示图层直接合成，不经 CPU 拷贝。
        NSDictionary *outputAttributes = @{
            (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
            (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
        };
        VTDecompressionOutputCallbackRecord callback = {&AppleVideoRenderer::decodedCallback, this};
        VTDecompressionSessionRef session = nullptr;
        const OSStatus status = VTDecompressionSessionCreate(kCFAllocatorDefault, format,
                                                             (__bridge CFDictionaryRef)decoderSpecification,
                                                             (__bridge CFDictionaryRef)outputAttributes, &callback, &session);
        if (status != noErr) {
            CFRelease(format);
            log::warn(kTag, "创建 H.264 解码会话失败（" + std::to_string(status) + "）");
            return false;
        }
        VTSessionSetProperty(session, kVTDecompressionPropertyKey_RealTime, kCFBooleanTrue);
        session_ = session;
        format_ = format;
        sps_ = std::move(newSps);
        pps_ = std::move(newPps);
        waitingForKeyframe_ = true;
        counters_->setDecoder(describeDecoder());
        const CMVideoDimensions dimensions = CMVideoFormatDescriptionGetDimensions(format);
        log::info(kTag, "H.264 解码器已创建（" + std::to_string(dimensions.width) + "×" +
                            std::to_string(dimensions.height) + "）");
        return true;
    }

    CodecInfo describeDecoder() const {
#if TARGET_OS_OSX
        CFTypeRef hardware = nullptr;
        const OSStatus status = VTSessionCopyProperty(session_, kVTDecompressionPropertyKey_UsingHardwareAcceleratedVideoDecoder,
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
        return {CodecKind::Hardware, "VideoToolbox"};  // iOS 真机只有硬件解码器
#endif
    }

    void invalidateSession() {
        if (session_ != nullptr) {
            VTDecompressionSessionWaitForAsynchronousFrames(session_);
            VTDecompressionSessionInvalidate(session_);
            CFRelease(session_);
            session_ = nullptr;
        }
        if (format_ != nullptr) {
            CFRelease(format_);
            format_ = nullptr;
        }
        if (imageFormat_ != nullptr) {
            CFRelease(imageFormat_);
            imageFormat_ = nullptr;
        }
        sps_.clear();
        pps_.clear();
        waitingForKeyframe_ = true;
    }

    static void decodedCallback(void *refcon, void *, OSStatus status, VTDecodeInfoFlags, CVImageBufferRef image,
                                CMTime, CMTime) {
        static_cast<AppleVideoRenderer *>(refcon)->onDecoded(status, image);
    }

    // 同步解码：回调与 decode 在同一线程上，可以直接改 decodeFailed_。
    void onDecoded(OSStatus status, CVImageBufferRef image) {
        if (status != noErr || image == nullptr) {
            decodeFailed_ = true;
            return;
        }
        counters_->framesDecoded.fetch_add(1, std::memory_order_relaxed);
        counters_->width.store(static_cast<int>(CVPixelBufferGetWidth(image)));
        counters_->height.store(static_cast<int>(CVPixelBufferGetHeight(image)));
        CMSampleBufferRef sample = makeSample(image);
        if (sample == nullptr) return;
        AVSampleBufferDisplayLayer *displayLayer = nil;
        {
            std::lock_guard<std::mutex> lock(layers_->mutex);
            if (layers_->last != nullptr) CFRelease(layers_->last);
            layers_->last = sample;
            CFRetain(sample);
            displayLayer = layers_->displayLayer;
        }
        if (displayLayer != nil) present(displayLayer, sample);
        CFRelease(sample);
    }

    /** 调用方负责释放；失败时返回 null。 */
    CMSampleBufferRef makeSample(CVImageBufferRef image) {
        if (imageFormat_ == nullptr || !CMVideoFormatDescriptionMatchesImageBuffer(imageFormat_, image)) {
            if (imageFormat_ != nullptr) CFRelease(imageFormat_);
            imageFormat_ = nullptr;
            if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, image, &imageFormat_) != noErr) {
                return nullptr;
            }
        }
        CMSampleTimingInfo timing = {kCMTimeInvalid, kCMTimeInvalid, kCMTimeInvalid};
        CMSampleBufferRef sample = nullptr;
        if (CMSampleBufferCreateReadyWithImageBuffer(kCFAllocatorDefault, image, imageFormat_, &timing, &sample) !=
            noErr) {
            return nullptr;
        }
        CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, true);
        if (attachments != nullptr && CFArrayGetCount(attachments) > 0) {
            auto dictionary = (CFMutableDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
            CFDictionarySetValue(dictionary, kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue);
        }
        return sample;
    }

    void present(AVSampleBufferDisplayLayer *displayLayer, CMSampleBufferRef sample) {
        // 图层进入失败状态（如显卡重置）后必须 flush 才能继续显示。
        if (displayLayer.status == AVQueuedSampleBufferRenderingStatusFailed) {
            log::warn(kTag, "显示图层进入失败状态（" + std::to_string(static_cast<long>(displayLayer.error.code)) + "），重置后继续");
            [displayLayer flush];
        }
        if (!loggedFirstPresent_) {
            loggedFirstPresent_ = true;
            log::info(kTag, "首帧已送显示图层");
        }
        [displayLayer enqueueSampleBuffer:sample];
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::shared_ptr<LayerState> layers_;
    dispatch_queue_t queue_;
    std::atomic<bool> stopped_{false};
    std::atomic<bool> everHadTarget_{false};
    void *target_ = nullptr;

    // 只在解码队列上访问。
    VTDecompressionSessionRef session_ = nullptr;
    CMVideoFormatDescriptionRef format_ = nullptr;
    CMVideoFormatDescriptionRef imageFormat_ = nullptr;
    std::vector<uint8_t> sps_;
    std::vector<uint8_t> pps_;
    bool waitingForKeyframe_ = true;
    bool decodeFailed_ = false;
    bool loggedFirstPresent_ = false;
    double lastKeyframeRequest_ = 0;
};

}  // namespace gorc::video::apple

namespace gorc::video {

int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe,
                       std::shared_ptr<ReceiverCounters> counters, std::unique_ptr<VideoRenderer> &out) {
    @autoreleasepool {
        auto renderer = std::make_unique<apple::AppleVideoRenderer>(std::move(requestKeyframe), std::move(counters));
        if (renderTarget != nullptr) renderer->setRenderTarget(renderTarget);
        out = std::move(renderer);
        return GORC_OK;
    }
}

}  // namespace gorc::video
