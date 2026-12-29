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

    /** 编码中更改目标码率（平均码率与单帧上限一起改），下一帧生效，不出关键帧。 */
    void setBitrate(int bitrateKbps);

    /** 编码中更改预期帧率（码控按它分配每帧的比特）。 */
    void setFrameRate(int fps);

    /** 等已提交的帧全部编完输出：画面静止后没有后续帧推着走，编码器可能攒着最后几帧不给。 */
    void flush();

    /** 这个会话用的是硬件还是软件编码器。 */
    CodecInfo info() const { return info_; }

    int width() const { return width_; }
    int height() const { return height_; }

    /** 停止：丢弃尚未输出的帧，返回后不再调用 sink。 */
    void stop();

private:
    static void outputCallback(void *refcon, void *frameRefcon, OSStatus status, VTEncodeInfoFlags flags,
                               CMSampleBufferRef sample);
    void handleOutput(OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sample);

    EncodedFrameSink sink_;
    VTCompressionSessionRef session_ = nullptr;
    CodecInfo info_;
    int width_ = 0;
    int height_ = 0;
    std::atomic<bool> stopped_{false};
    std::atomic<bool> loggedFailure_{false};
};

}  // namespace gorc::video::apple
