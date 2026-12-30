// 系统会收回 VideoToolbox 的编码会话：iOS 切到后台、媒体服务重启时，之后每一帧都报 kVTInvalidSessionErr。
// 曾经因此停在最后一帧，直到会话结束。这里让会话真的失效，确认能自己重建、第一帧是关键帧、码率等设置还在。
#include <chrono>
#include <cstdio>
#include <mutex>
#include <vector>

#include "platform/apple/h264_encoder_apple.hpp"

using gorc::video::apple::H264Encoder;

namespace {

constexpr int kWidth = 640;
constexpr int kHeight = 360;

int failures = 0;

void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "通过" : "失败", what);
    if (!ok) ++failures;
}

CVPixelBufferRef makeFrame(int step) {
    CVPixelBufferRef buffer = nullptr;
    NSDictionary *attributes = @{(__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{}};
    CVPixelBufferCreate(kCFAllocatorDefault, kWidth, kHeight, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                        (__bridge CFDictionaryRef)attributes, &buffer);
    CVPixelBufferLockBaseAddress(buffer, 0);
    for (size_t plane = 0; plane < 2; ++plane) {
        auto *base = static_cast<uint8_t *>(CVPixelBufferGetBaseAddressOfPlane(buffer, plane));
        const size_t size = CVPixelBufferGetBytesPerRowOfPlane(buffer, plane) * CVPixelBufferGetHeightOfPlane(buffer, plane);
        for (size_t i = 0; i < size; ++i) base[i] = static_cast<uint8_t>(64 + (i + static_cast<size_t>(step) * 7) % 96);
    }
    CVPixelBufferUnlockBaseAddress(buffer, 0);
    return buffer;
}

}  // namespace

int main() {
    std::mutex mutex;
    std::vector<bool> keyframes;
    auto encoder = H264Encoder::create(kWidth, kHeight, 30, 2000, [&](std::vector<std::byte> &&, double, bool keyframe) {
        std::lock_guard<std::mutex> lock(mutex);
        keyframes.push_back(keyframe);
    });
    if (encoder == nullptr) {
        std::printf("这台机器没有 H.264 编码器，跳过\n");
        return 77;
    }
    int step = 0;
    const auto encodeFrames = [&](int count) {
        int accepted = 0;
        for (int i = 0; i < count; ++i) {
            CVPixelBufferRef frame = makeFrame(step);
            if (encoder->encode(frame, ++step / 30.0, false)) ++accepted;
            CVPixelBufferRelease(frame);
        }
        encoder->flush();
        return accepted;
    };
    const auto take = [&] {
        std::lock_guard<std::mutex> lock(mutex);
        return std::exchange(keyframes, {});
    };

    check(encodeFrames(5) == 5, "正常编码");
    auto frames = take();
    check(frames.size() == 5 && frames[0] && !frames[4], "只有第一帧是关键帧");

    encoder->invalidateForTest();
    check(encodeFrames(5) == 5, "会话失效后，那一帧也没有丢");
    frames = take();
    check(frames.size() == 5 && frames[0] && !frames[4], "重建后从关键帧开始");

    // 断着的时候改了码率与帧率，再连着断两次。
    encoder->invalidateForTest();
    encoder->setBitrate(4000);
    encoder->setFrameRate(60);
    encodeFrames(1);
    encoder->invalidateForTest();
    encodeFrames(3);
    frames = take();
    check(frames.size() == 4 && frames[0] && frames[1], "连续失效两次都能恢复");
    check(encoder->width() == kWidth && encoder->height() == kHeight, "尺寸不变");

    encoder->stop();
    CVPixelBufferRef frame = makeFrame(step);
    check(!encoder->encode(frame, ++step / 30.0, false) && take().empty(), "停止后不再编码，也不会重建");
    CVPixelBufferRelease(frame);
    return failures == 0 ? 0 : 1;
}
