#include "platform/windows/d3d11_video.hpp"

#include <d3d10.h>
#include <dxgi1_2.h>

#include <iterator>
#include <string>

#include "util/log.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";

D3D11_VIDEO_PROCESSOR_COLOR_SPACE colorSpaceFor(DXGI_FORMAT format) {
    D3D11_VIDEO_PROCESSOR_COLOR_SPACE space{};
    if (format == DXGI_FORMAT_NV12) {
        // 与 macOS 端一致：BT.709、limited range（16–235），两端编解码对颜色的理解相同。
        space.YCbCr_Matrix = 1;
        space.Nominal_Range = static_cast<UINT>(D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235);
    } else {
        space.RGB_Range = 0;  // 全范围 0–255
    }
    return space;
}

HRESULT createDevice(IDXGIAdapter *adapter, UINT flags, ComPtr<ID3D11Device> &device,
                     ComPtr<ID3D11DeviceContext> &context) {
    const D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_1,
                                        D3D_FEATURE_LEVEL_10_0};
    // 指定显卡时驱动类型必须是 UNKNOWN。
    const D3D_DRIVER_TYPE driver = adapter != nullptr ? D3D_DRIVER_TYPE_UNKNOWN : D3D_DRIVER_TYPE_HARDWARE;
    return D3D11CreateDevice(adapter, driver, nullptr, flags, levels, static_cast<UINT>(std::size(levels)),
                             D3D11_SDK_VERSION, &device, nullptr, &context);
}

}  // namespace

HRESULT createVideoDevice(IDXGIAdapter *adapter, ComPtr<ID3D11Device> &device, ComPtr<ID3D11DeviceContext> &context) {
    HRESULT hr = createDevice(adapter, D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT, device,
                              context);
    if (FAILED(hr)) {
        log::info(kTag, "显卡不支持 D3D11 视频接口（" + hresultText(hr) + "），改用 CPU 处理画面");
        hr = createDevice(adapter, D3D11_CREATE_DEVICE_BGRA_SUPPORT, device, context);
    }
    ComPtr<ID3D10Multithread> multithread;
    if (SUCCEEDED(hr) && SUCCEEDED(device.As(&multithread))) multithread->SetMultithreadProtected(TRUE);
    return hr;
}

AdapterInfo describeAdapter(ID3D11Device *device) {
    constexpr UINT kMicrosoftVendor = 0x1414;
    AdapterInfo info;
    ComPtr<IDXGIDevice> dxgiDevice;
    ComPtr<IDXGIAdapter> adapter;
    DXGI_ADAPTER_DESC desc{};
    if (device == nullptr || FAILED(device->QueryInterface(IID_PPV_ARGS(&dxgiDevice))) ||
        FAILED(dxgiDevice->GetAdapter(&adapter)) || FAILED(adapter->GetDesc(&desc))) {
        return info;
    }
    info.name = toUtf8(desc.Description);
    info.vendorId = desc.VendorId;
    info.luid = desc.AdapterLuid;
    info.software = desc.VendorId == kMicrosoftVendor;
    return info;
}

bool deviceRemoved(ID3D11Device *device) { return device != nullptr && device->GetDeviceRemovedReason() != S_OK; }

VideoBlitter::VideoBlitter(ID3D11Device *device, ID3D11DeviceContext *context) {
    // 设备不带视频支持时查询失败，configure 随之返回 false。
    if (device != nullptr) device->QueryInterface(IID_PPV_ARGS(&videoDevice_));
    if (context != nullptr) context->QueryInterface(IID_PPV_ARGS(&videoContext_));
}

bool VideoBlitter::configure(UINT inputWidth, UINT inputHeight, DXGI_FORMAT inputFormat, UINT outputWidth,
                             UINT outputHeight, DXGI_FORMAT outputFormat) {
    if (processor_ && inputWidth == inputWidth_ && inputHeight == inputHeight_ && outputWidth == outputWidth_ &&
        outputHeight == outputHeight_ && inputFormat == inputFormat_ && outputFormat == outputFormat_) {
        return true;
    }
    processor_.Reset();
    enumerator_.Reset();
    if (!videoDevice_ || !videoContext_) return false;

    D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
    content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    content.InputFrameRate = {60, 1};
    content.InputWidth = inputWidth;
    content.InputHeight = inputHeight;
    content.OutputFrameRate = {60, 1};
    content.OutputWidth = outputWidth;
    content.OutputHeight = outputHeight;
    content.Usage = D3D11_VIDEO_USAGE_OPTIMAL_SPEED;
    HRESULT hr = videoDevice_->CreateVideoProcessorEnumerator(&content, &enumerator_);
    UINT inputSupport = 0;
    UINT outputSupport = 0;
    if (SUCCEEDED(hr)) hr = enumerator_->CheckVideoProcessorFormat(inputFormat, &inputSupport);
    if (SUCCEEDED(hr)) hr = enumerator_->CheckVideoProcessorFormat(outputFormat, &outputSupport);
    if (SUCCEEDED(hr) && ((inputSupport & D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_INPUT) == 0 ||
                          (outputSupport & D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_OUTPUT) == 0)) {
        hr = E_NOTIMPL;
    }
    if (SUCCEEDED(hr)) hr = videoDevice_->CreateVideoProcessor(enumerator_.Get(), 0, &processor_);
    if (FAILED(hr)) {
        if (!loggedConfigureFailure_) {
            loggedConfigureFailure_ = true;
            log::info(kTag, "显卡视频处理器不可用（" + hresultText(hr) + "）");
        }
        processor_.Reset();
        enumerator_.Reset();
        return false;
    }
    videoContext_->VideoProcessorSetStreamFrameFormat(processor_.Get(), 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
    // 关掉驱动的自动画质增强（降噪、锐化等）：屏幕内容要原样，且这些处理会增加耗时。
    videoContext_->VideoProcessorSetStreamAutoProcessingMode(processor_.Get(), 0, FALSE);
    const D3D11_VIDEO_PROCESSOR_COLOR_SPACE inputSpace = colorSpaceFor(inputFormat);
    const D3D11_VIDEO_PROCESSOR_COLOR_SPACE outputSpace = colorSpaceFor(outputFormat);
    videoContext_->VideoProcessorSetStreamColorSpace(processor_.Get(), 0, &inputSpace);
    videoContext_->VideoProcessorSetOutputColorSpace(processor_.Get(), &outputSpace);
    D3D11_VIDEO_COLOR black{};
    black.RGBA.A = 1.0f;
    videoContext_->VideoProcessorSetOutputBackgroundColor(processor_.Get(), FALSE, &black);
    inputWidth_ = inputWidth;
    inputHeight_ = inputHeight;
    outputWidth_ = outputWidth;
    outputHeight_ = outputHeight;
    inputFormat_ = inputFormat;
    outputFormat_ = outputFormat;
    return true;
}

BlitResult VideoBlitter::blit(ID3D11Texture2D *input, UINT arraySlice, const RECT &source, ID3D11Texture2D *output,
                              const RECT &dest) {
    if (!processor_) return BlitResult::NotConfigured;
    D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inputDesc{};
    inputDesc.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
    inputDesc.Texture2D.MipSlice = 0;
    inputDesc.Texture2D.ArraySlice = arraySlice;
    ComPtr<ID3D11VideoProcessorInputView> inputView;
    HRESULT hr = videoDevice_->CreateVideoProcessorInputView(input, enumerator_.Get(), &inputDesc, &inputView);
    if (FAILED(hr)) return fail(BlitResult::InputViewFailed, "创建输入视图", hr);
    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outputDesc{};
    outputDesc.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    outputDesc.Texture2D.MipSlice = 0;
    ComPtr<ID3D11VideoProcessorOutputView> outputView;
    hr = videoDevice_->CreateVideoProcessorOutputView(output, enumerator_.Get(), &outputDesc, &outputView);
    if (FAILED(hr)) return fail(BlitResult::OutputViewFailed, "创建输出视图", hr);
    const RECT target{0, 0, static_cast<LONG>(outputWidth_), static_cast<LONG>(outputHeight_)};
    videoContext_->VideoProcessorSetStreamSourceRect(processor_.Get(), 0, TRUE, &source);
    videoContext_->VideoProcessorSetStreamDestRect(processor_.Get(), 0, TRUE, &dest);
    videoContext_->VideoProcessorSetOutputTargetRect(processor_.Get(), TRUE, &target);
    D3D11_VIDEO_PROCESSOR_STREAM stream{};
    stream.Enable = TRUE;
    stream.pInputSurface = inputView.Get();
    hr = videoContext_->VideoProcessorBlt(processor_.Get(), outputView.Get(), 0, 1, &stream);
    if (FAILED(hr)) return fail(BlitResult::BltFailed, "转换", hr);
    return BlitResult::Ok;
}

BlitResult VideoBlitter::fail(BlitResult result, const char *step, HRESULT hr) {
    const unsigned bit = 1u << static_cast<unsigned>(result);
    if ((loggedBlitFailures_ & bit) == 0) {
        loggedBlitFailures_ |= bit;
        log::warn(kTag, std::string("视频处理器") + step + "失败（" + hresultText(hr) + "）");
    }
    return result;
}

}  // namespace gorc::win
