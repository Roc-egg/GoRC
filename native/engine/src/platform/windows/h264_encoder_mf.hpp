// Media Foundation H.264 软件编码（docs/04 §5 的 Windows 一栏）：低延迟模式、CBR、无 B 帧、只按需出关键帧，
// 输出 Annex-B，关键帧以 SPS/PPS 开头，接收端随时可以从关键帧起播。
//
// 用系统自带的同步 H.264 编码 MFT，输入系统内存里的 NV12：任何 Windows 10/11 都有，流程简单可靠，但占 CPU。
// 有显卡编码器时用 h264_encoder_hw；没有、或它出了问题时退回这里（虚拟机、没装显卡驱动、同时编码的程序太多），
// 合成测试画面也用它。
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>

#include "video/video_pipeline.hpp"

namespace gorc::win {

class H264EncoderMf {
public:
    /**
     * 创建并开始编码会话；宽高为偶数。必须在已进入 COM 套间的线程上调用，之后的 encode/stop 也在同一线程。
     * 失败返回 nullptr（已记录日志）。
     */
    static std::unique_ptr<H264EncoderMf> create(int width, int height, int fps, int bitrateKbps,
                                                 video::EncodedFrameSink sink);

    ~H264EncoderMf();
    H264EncoderMf(const H264EncoderMf &) = delete;
    H264EncoderMf &operator=(const H264EncoderMf &) = delete;

    /**
     * 同步编码一帧 NV12（Y 平面 height 行、UV 平面 height/2 行，各带行跨度），输出直接交给 sink。
     * timestampSeconds 必须单调递增。
     */
    void encode(const uint8_t *luma, size_t lumaPitch, const uint8_t *chroma, size_t chromaPitch,
                double timestampSeconds, bool forceKeyframe);

    /**
     * 编码中更改目标码率（CODECAPI_AVEncCommonMeanBitRate），下一帧生效。编码器不支持动态修改时返回 false，
     * 调用方改为按新码率重建编码器。
     */
    bool setBitrate(int bitrateKbps);

    /** 停止：返回后不再调用 sink。 */
    void stop();

    struct Impl;

private:
    explicit H264EncoderMf(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};

}  // namespace gorc::win
