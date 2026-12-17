// D3D11 视频处理器（ID3D11VideoProcessor）：在 GPU 上一次完成缩放与颜色转换，不需要着色器。
// - 采集端：桌面 BGRA → NV12（BT.709 limited），送编码器；
// - 接收端：解码出的 NV12 → 交换链 BGRA，等比缩放、其余部分填黑。
// 主流显卡驱动都支持；不支持（基本显示驱动、部分虚拟机）时 configure 返回 false，调用方退回 CPU 路径或报告不支持。
// 只在单个线程上使用（D3D11 立即上下文不是线程安全的）。
#pragma once

#include <d3d11.h>

#include "platform/windows/win_common.hpp"

namespace gorc::win {

/** 创建带视频支持的 D3D11 设备；adapter 为空时用默认显卡。失败时退回不带视频支持的设备（只能走 CPU 路径）。 */
HRESULT createVideoDevice(IDXGIAdapter *adapter, ComPtr<ID3D11Device> &device, ComPtr<ID3D11DeviceContext> &context);

/** blit 的结果：失败时指出是哪一步，调用方据此换输出方式、换纹理或退回 CPU。 */
enum class BlitResult { Ok, NotConfigured, InputViewFailed, OutputViewFailed, BltFailed };

class VideoBlitter {
public:
    VideoBlitter(ID3D11Device *device, ID3D11DeviceContext *context);

    /** 准备输入、输出的尺寸与格式（BGRA 视为全范围 RGB，NV12 视为 BT.709 limited）；参数不变时复用。 */
    bool configure(UINT inputWidth, UINT inputHeight, DXGI_FORMAT inputFormat, UINT outputWidth, UINT outputHeight,
                   DXGI_FORMAT outputFormat);

    /**
     * 把 input 第 arraySlice 个子资源的 source 区域画到 output 的 dest 区域；目标其余部分填黑。
     * 不同驱动对输入、输出纹理的绑定标志要求不一，失败的步骤各记一次日志。
     */
    BlitResult blit(ID3D11Texture2D *input, UINT arraySlice, const RECT &source, ID3D11Texture2D *output,
                    const RECT &dest);

private:
    BlitResult fail(BlitResult result, const char *step, HRESULT hr);

    ComPtr<ID3D11VideoDevice> videoDevice_;
    ComPtr<ID3D11VideoContext> videoContext_;
    ComPtr<ID3D11VideoProcessorEnumerator> enumerator_;
    ComPtr<ID3D11VideoProcessor> processor_;
    UINT inputWidth_ = 0;
    UINT inputHeight_ = 0;
    UINT outputWidth_ = 0;
    UINT outputHeight_ = 0;
    DXGI_FORMAT inputFormat_ = DXGI_FORMAT_UNKNOWN;
    DXGI_FORMAT outputFormat_ = DXGI_FORMAT_UNKNOWN;
    bool loggedConfigureFailure_ = false;
    unsigned loggedBlitFailures_ = 0;  // 按 BlitResult 取位，每种失败只记一次
};

}  // namespace gorc::win
