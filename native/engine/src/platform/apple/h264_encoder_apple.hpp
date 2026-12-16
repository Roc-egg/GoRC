// VideoToolbox H.264 实时编码器（docs/04 §5）：屏幕采集与合成测试画面共用。只在 Apple 平台的 .mm 中包含。
#pragma once

#include <CoreMedia/CoreMedia.h>
#include <CoreVideo/CoreVideo.h>
#include <VideoToolbox/VideoToolbox.h>

#include <atomic>
#include <memory>

#include "video/video_pipeline.hpp"

namespace gorc::video::apple {

class H264Encoder {
public:
    /** 创建编码会话；输入缓冲应为 width × height（NV12 最佳，零拷贝）。失败返回 nullptr。 */
    static std::unique_ptr<H264Encoder> create(int width, int height, int fps, int bitrateKbps, EncodedFrameSink sink);

    /** 只供 create 使用。 */
    explicit H264Encoder(EncodedFrameSink sink);
    ~H264Encoder();
    H264Encoder(const H264Encoder &) = delete;
    H264Encoder &operator=(const H264Encoder &) = delete;

    /** 提交一帧；timestampSeconds 必须单调递增。编码结果异步交给 sink。 */
    void encode(CVPixelBufferRef buffer, double timestampSeconds, bool forceKeyframe);

    /** 停止：丢弃尚未输出的帧，返回后不再调用 sink。 */
    void stop();

private:
    static void outputCallback(void *refcon, void *frameRefcon, OSStatus status, VTEncodeInfoFlags flags,
                               CMSampleBufferRef sample);
    void handleOutput(OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sample);

    EncodedFrameSink sink_;
    VTCompressionSessionRef session_ = nullptr;
    std::atomic<bool> stopped_{false};
    std::atomic<bool> loggedFailure_{false};
};

}  // namespace gorc::video::apple
