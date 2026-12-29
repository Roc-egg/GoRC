// Media Foundation H.264 解码（docs/04 §6 的 Windows 一栏）：系统自带的同步解码 MFT，低延迟模式（不攒帧）。
// 给它 D3D11 设备时用显卡解码（DXVA），输出留在显存里，直接拿去呈现；不给设备就是软件解码，输出系统内存里的 NV12，
// 任何 Windows 10/11 上都可用。两种方式的输入、低延迟与时间标记完全一样，由渲染器决定用哪种、什么时候退回软件。
#pragma once

#include <d3d11.h>
#include <mfidl.h>

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>

namespace gorc::win {

class H264DecoderMf {
public:
    /**
     * 解码出的一帧 NV12，只在回调期间有效。硬件解码时 texture 不为空、data 为空：画面是纹理数组里的一张，
     * 要留到回调之后（重画用）就同时持有 texture 与 sample——sample 放掉之后解码器会把这一张拿去写别的帧。
     */
    struct Frame {
        ID3D11Texture2D *texture;
        UINT arraySlice;
        IMFSample *sample;
        const uint8_t *data;  // Y 平面起点；UV 平面紧随其后，位于 data + pitch * bufferHeight
        size_t pitch;
        int bufferWidth;   // 缓冲尺寸（解码器按宏块对齐，如 1920×1088）
        int bufferHeight;
        int visibleLeft;  // 有效画面区域（如 1920×1080）
        int visibleTop;
        int visibleWidth;
        int visibleHeight;
        int64_t tag;  // decode 时给的标记（采集时刻），解码器没有带回时为 INT64_MIN
    };
    using FrameCallback = std::function<void(const Frame &)>;

    /**
     * 必须在已进入 COM 套间的线程上调用，之后的方法也在同一线程。device 不为空时用它所在的显卡解码，显卡或驱动不支持
     * 就返回 nullptr，不会悄悄改用软件；为空时用软件解码。失败返回 nullptr（已记录日志）。
     */
    static std::unique_ptr<H264DecoderMf> create(ID3D11Device *device);

    /** 创建时给了显卡设备。 */
    bool hardware() const;

    /** 硬件解码所在的显卡名称；软件解码为空。 */
    const std::string &adapter() const;

    ~H264DecoderMf();
    H264DecoderMf(const H264DecoderMf &) = delete;
    H264DecoderMf &operator=(const H264DecoderMf &) = delete;

    /**
     * 送入一帧 Annex-B，解码出的帧同步交给 onFrame。tag 随这一帧经样本时间带到输出（Frame::tag）：低延迟模式下通常
     * 当场输出，解码器延后输出时也能对上是哪一帧。返回 false 表示解码出错，调用方应等关键帧并 reset。
     */
    bool decode(const uint8_t *data, size_t size, int64_t tag, const FrameCallback &onFrame);

    /** 丢弃解码器内部状态（出错后从下一个关键帧重新开始）。 */
    void reset();

    struct Impl;

private:
    explicit H264DecoderMf(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};

}  // namespace gorc::win
