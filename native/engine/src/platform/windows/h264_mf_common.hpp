// Media Foundation H.264 编解码的公共部分：编码参数与媒体类型、编码输出的整理、把 D3D11 设备交给 MFT。
// 软件编码（h264_encoder_mf）、硬件编码（h264_encoder_hw）与解码（h264_decoder_mf）共用，两种编码器的输出因此完全同一个样子。
#pragma once

#include "platform/windows/win_common.hpp"

#include <d3d11.h>
#include <mfidl.h>
#include <strmif.h>

#include <cstddef>
#include <cstdint>
#include <vector>

namespace gorc::win {

/** Media Foundation 的时间单位为 100 ns。 */
constexpr LONGLONG kMfTicksPerSecond = 10'000'000;

/** 可选参数设置失败只记调试日志：不同系统版本、编码器支持的参数不同，缺一个不影响出画面。返回是否成功。 */
bool setCodecUInt(ICodecAPI *codec, const GUID &key, ULONG number, const char *name);
bool setCodecBool(ICodecAPI *codec, const GUID &key, bool flag, const char *name);

/** 逐行扫描、方形像素、BT.709 limited 的视频类型。颜色信息由编码器写进 VUI，接收端（包括 VideoToolbox）据此还原。 */
HRESULT createVideoType(const GUID &subtype, int width, int height, int fps, ComPtr<IMFMediaType> &type);

/** 把设备包成 MFT 要的设备管理器。MFT 只借用它，调用方要保证它活得比 MFT 久。 */
HRESULT createDeviceManager(ID3D11Device *device, ComPtr<IMFDXGIDeviceManager> &manager);

/**
 * 把编码器的一份输出整理成对外约定的一帧 Annex-B（video_pipeline.hpp 的 EncodedFrameSink）。
 *
 * 收发两端都靠“第一个包是 SPS”认关键帧的开头（rtp/video_send_handler.cpp、rtp/frame_assembler.hpp），而各家编码器的习惯不同：
 * 有的在最前面放 AUD，有的只在第一个关键帧带参数集，有的在普通帧前面也重复。这里统一成：
 * - 关键帧：SPS、PPS 在最前面，自己没带就补上最近一份；
 * - 普通帧：不带参数集，否则会被当成关键帧的开头；
 * - 去掉 AUD 与恒定码率编码器塞的填充数据，对解码没有用，只占带宽。
 */
class EncodedFrameBuilder {
public:
    /** 输出类型里可能带着参数集（MF_MT_MPEG_SEQUENCE_HEADER）：有的编码器只放在这里，码流里一直没有。 */
    void seed(IMFMediaType *outputType);

    /** 成功返回 true。没有画面数据、或者是关键帧却一直没有拿到参数集时返回 false。 */
    bool build(IMFSample *sample, std::vector<std::byte> &frame, bool &keyframe);

private:
    using Nal = std::vector<uint8_t>;
    std::vector<Nal> sps_;
    std::vector<Nal> pps_;
};

}  // namespace gorc::win
