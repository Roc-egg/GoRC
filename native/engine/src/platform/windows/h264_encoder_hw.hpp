// 显卡的 H.264 硬件编码（docs/04 §5 的 Windows 一栏）：各显卡厂商的 Media Foundation 编码器（NVENC、AMF、Quick Sync），
// 输入采集设备上的 NV12 纹理，画面不经过系统内存。码控、关键帧与输出格式的约定与软件编码（h264_encoder_mf）相同。
//
// 这些编码器是异步的：什么时候能收下一帧、什么时候有输出，都由事件通知。这里用一个事件线程取输出并立即交给 sink，
// 采集线程只在编码器收得下时才提交，所以每次编的都是最新画面，不会在编码器里排队。
//
// 驱动的好坏差别很大，所以：
// - 创建时先自检：送几帧，要求限时内一帧进一帧出、能按要求出关键帧，做不到就当作没有硬件编码器；
// - 运行中不再输出、连续报错时 failed 变为 true，由调用方重建或改用软件编码；
// - 所有等待都有上限，驱动卡死时宁可漏掉它的资源，也不让采集线程跟着卡住。
#pragma once

#include <d3d11.h>

#include <cstdint>
#include <memory>
#include <string>

#include "platform/windows/win_common.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::win {

class H264EncoderHw {
public:
    /**
     * 在 device 所在的显卡上创建并自检；宽高为偶数。必须在已进入 COM 套间的线程上调用，之后除 sink 外的方法也在同一线程。
     * sink 在编码器自己的事件线程上调用。没有可用的硬件编码器时返回 nullptr（已记录原因）。
     */
    static std::unique_ptr<H264EncoderHw> create(ID3D11Device *device, int width, int height, int fps, int bitrateKbps,
                                                 video::EncodedFrameSink sink);

    ~H264EncoderHw();
    H264EncoderHw(const H264EncoderHw &) = delete;
    H264EncoderHw &operator=(const H264EncoderHw &) = delete;

    /** 编码器现在收得下一帧。 */
    bool ready();

    /** 最多等 timeoutSeconds，直到收得下一帧或出了故障。 */
    void waitReady(double timeoutSeconds);

    /** 已经不能用了（不再输出、连续报错、驱动没有响应）；原因已记录。调用方停掉它，另建一个编码器。 */
    bool failed();

    /** 下一帧要画进去的 NV12 纹理：编码器已经不用它了。画好后调用 encode。 */
    ID3D11Texture2D *nextInput();

    /**
     * 提交 nextInput 返回的那张纹理。timestampSeconds 必须单调递增。
     * 返回 false 表示这一帧没有交出去（ready 为 false 时提交，或编码器报错），调用方稍后重试或检查 failed。
     */
    bool encode(double timestampSeconds, bool forceKeyframe);

    /** 编码中更改目标码率，下一帧生效；不支持时返回 false，调用方按新码率重建。 */
    bool setBitrate(int bitrateKbps);

    /** 驱动给编码器起的名称，如“NVIDIA H.264 Encoder MFT”。 */
    std::string name() const;

    /** 停止：返回后不再调用 sink。最多等几秒，正常情况下几十毫秒。 */
    void stop();

    class Session;

private:
    explicit H264EncoderHw(std::shared_ptr<Session> session);
    std::shared_ptr<Session> session_;
};

}  // namespace gorc::win
