// H.264 编码（ADR-036）：BGRx 画面 → 缩放 → 转换 → 编码器 → Annex-B。编码器逐个试，硬件优先，软件兜底。
#pragma once

#include <gst/gst.h>

#include <atomic>
#include <functional>
#include <memory>
#include <string>

#include "platform/linux/gst_common.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::gst {

struct EncoderFormat {
    int sourceWidth = 0;  // 送进来的画面
    int sourceHeight = 0;
    const char *pixelFormat = "BGRx";
    int width = 0;  // 编码尺寸，偶数
    int height = 0;
    int fps = 60;
    int bitrateKbps = 12000;
};

class H264EncoderGst {
public:
    /** 选一个能启动的编码器；都不行返回空。 */
    static std::unique_ptr<H264EncoderGst> create(const EncoderFormat &format, video::EncodedFrameSink sink);
    ~H264EncoderGst();
    H264EncoderGst(const H264EncoderGst &) = delete;
    H264EncoderGst &operator=(const H264EncoderGst &) = delete;

    /** 送入一帧；buffer 的所有权随之转移，时间戳在这里写。编码跟不上时丢掉旧的，不排队。 */
    bool encode(GstBuffer *buffer, double timestampSeconds, bool keyframe);
    /** 播放中改码率；这个编码器不支持时返回 false，由调用方重建。 */
    bool setBitrate(int kbps);
    /** 编码器中途出错（显卡重置、驱动不支持这个尺寸）：之后要重建，会改用下一个。 */
    bool failed();
    const EncoderFormat &format() const { return format_; }
    const std::string &name() const { return name_; }

private:
    explicit H264EncoderGst(const EncoderFormat &format, video::EncodedFrameSink sink);
    bool start(size_t candidate);
    static GstFlowReturn onSample(GstElement *sink, gpointer self);
    void deliver(GstSample *sample);

    EncoderFormat format_;
    video::EncodedFrameSink sink_;
    std::string name_;
    size_t candidate_ = 0;
    Pipeline pipeline_;
    Bus bus_;
    GstElement *source_ = nullptr;  // 归 pipeline_ 所有
    GstElement *encoder_ = nullptr;
    GstElement *output_ = nullptr;
    unsigned keyframes_ = 0;
    std::atomic<uint64_t> submitted_{0};
    std::atomic<uint64_t> delivered_{0};
    double startedAt_ = 0;
};

}  // namespace gorc::gst
