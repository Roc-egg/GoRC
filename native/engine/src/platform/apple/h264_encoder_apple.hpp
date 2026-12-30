// VideoToolbox H.264 实时编码器（docs/04 §5）：屏幕采集与合成测试画面共用。只在 Apple 平台的 .mm 中包含。
#pragma once

#include <CoreMedia/CoreMedia.h>
#include <CoreVideo/CoreVideo.h>
#include <VideoToolbox/VideoToolbox.h>

#include <atomic>
#include <chrono>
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

    /**
     * 提交一帧；timestampSeconds 必须单调递增。编码结果异步交给 sink。
     *
     * 系统会收回编码会话（iOS 切到后台、媒体服务重启），这时自动重建并把这一帧再交一次，重建后的第一帧是关键帧。
     * 返回 false 表示这一帧没有编成：屏幕静止时不会再有新的帧，调用方要过一会儿再交一次。
     */
    bool encode(CVPixelBufferRef buffer, double timestampSeconds, bool forceKeyframe);

    /** 已经交上去的帧，结果回来时才发现会话没了；再交一次就会重建。 */
    bool lost() const { return lost_.load(); }

    /** 只供测试：像系统那样让会话失效。 */
    void invalidateForTest();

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
    /** 按当前参数建立编码会话；quiet 时失败不记日志（正在反复重试）。 */
    bool open(bool quiet);
    /** 放掉已经失效的会话，下一次 encode 重建。 */
    void onLost(OSStatus status);

    EncodedFrameSink sink_;
    VTCompressionSessionRef session_ = nullptr;
    CodecInfo info_;
    int width_ = 0;
    int height_ = 0;
    int fps_ = 0;
    int bitrateKbps_ = 0;
    /** 重建失败后，到这个时刻才再试：建立会话要几毫秒到几十毫秒，不能每帧都试。 */
    std::chrono::steady_clock::time_point nextOpen_{};
    std::atomic<bool> lost_{false};
    /** 会话没了，还没有重新编出画面；只为了每次中断只记一条日志。 */
    std::atomic<bool> interrupted_{false};
    std::atomic<bool> stopped_{false};
    std::atomic<bool> loggedFailure_{false};
};

}  // namespace gorc::video::apple
