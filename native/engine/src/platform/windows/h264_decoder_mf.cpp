#include "platform/windows/h264_decoder_mf.hpp"

#include "platform/windows/h264_mf_common.hpp"

#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <strmif.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <deque>
#include <string>
#include <utility>

#include "platform/windows/d3d11_video.hpp"
#include "util/log.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";
/** 一次 ProcessOutput 循环的上限，防止异常的解码器让循环停不下来。 */
constexpr int kMaxOutputsPerInput = 16;
/** 送给解码器的样本时间只需单调递增，按 60 fps 的帧长累加（100 ns 单位）。 */
constexpr LONGLONG kFrameTicks = 166'667;
/** 等待输出的帧标记上限：低延迟模式下解码器最多延后一两帧，再多说明它不带回样本时间。 */
constexpr size_t kMaxPendingTags = 16;
/** 还不知道画面尺寸时的输出缓冲大小：此时解码器只会回报格式变化，不会真正写入。 */
constexpr DWORD kProbeBufferSize = 4096;
/** 硬件解码的输出纹理至少备这么多张（不含参考帧）：渲染器留着一张供重画，正在呈现的又是一张。 */
constexpr UINT32 kMinOutputSamples = 4;
/** H.264 VLD（不含胶片颗粒），即 D3D11_DECODER_PROFILE_H264_VLD_NOFGT；写在这里省得为一个常量多链接 dxguid.lib。 */
constexpr GUID kH264Profile = {0x1b81be68, 0xa0c7, 0x11d3, {0xb9, 0x84, 0x00, 0xc0, 0x4f, 0x2e, 0x73, 0xc5}};

/**
 * 显卡能不能解 H.264。必须先问清楚：给了设备而显卡不支持时，系统的解码器会不声不响地改用软件解码，
 * 再把画面传进显存，比我们自己的软件路径还慢，日志上却看不出来。
 */
bool canDecodeH264(ID3D11Device *device) {
    ComPtr<ID3D11VideoDevice> video;
    BOOL supported = FALSE;
    return SUCCEEDED(device->QueryInterface(IID_PPV_ARGS(&video))) &&
           SUCCEEDED(video->CheckVideoDecoderFormat(&kH264Profile, DXGI_FORMAT_NV12, &supported)) && supported != FALSE;
}

}  // namespace

struct H264DecoderMf::Impl {
    std::string adapter;
    ComPtr<IMFDXGIDeviceManager> manager;  // 硬件解码时不为空；解码器借用它，所以声明在前、最后释放
    ComPtr<IMFTransform> transform;
    ComPtr<IMFSample> outputSample;
    ComPtr<IMFMediaBuffer> outputBuffer;
    DWORD outputBufferSize = 0;
    DWORD outputBufferNeeded = kProbeBufferSize;
    bool providesSamples = false;
    UINT32 bufferWidth = 0;
    UINT32 bufferHeight = 0;
    LONG stride = 0;
    RECT visible{};
    LONGLONG nextTime = 0;
    std::deque<std::pair<LONGLONG, int64_t>> tags;  // 送入的样本时间 → 帧标记，按时间递增
    bool loggedFailure = false;
    bool loggedMemoryOutput = false;

    void logFailureOnce(const char *what, HRESULT hr) {
        if (loggedFailure) return;
        loggedFailure = true;
        log::warn(kTag, std::string(what) + "失败（" + hresultText(hr) + "），后续同类错误不再记录");
    }

    /** 选 NV12 输出；尺寸未知（还没见到 SPS）时可能失败，首帧后经 STREAM_CHANGE 再选。 */
    bool selectOutputType() {
        for (DWORD index = 0;; ++index) {
            ComPtr<IMFMediaType> type;
            if (FAILED(transform->GetOutputAvailableType(0, index, &type))) return false;
            GUID subtype{};
            if (FAILED(type->GetGUID(MF_MT_SUBTYPE, &subtype)) || subtype != MFVideoFormat_NV12) continue;
            if (FAILED(transform->SetOutputType(0, type.Get(), 0))) return false;
            readFormat(type.Get());
            refreshOutputInfo();
            return true;
        }
    }

    void readFormat(IMFMediaType *type) {
        bufferWidth = 0;
        bufferHeight = 0;
        MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &bufferWidth, &bufferHeight);
        UINT32 defaultStride = 0;
        stride = SUCCEEDED(type->GetUINT32(MF_MT_DEFAULT_STRIDE, &defaultStride))
                     ? static_cast<LONG>(static_cast<INT32>(defaultStride))
                     : static_cast<LONG>(bufferWidth);
        // 解码缓冲按宏块对齐（1080 → 1088），有效区域在显示孔径里；没有孔径信息时用整个缓冲。
        MFVideoArea area{};
        const auto areaSize = static_cast<UINT32>(sizeof(area));
        if (SUCCEEDED(type->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8 *>(&area), areaSize, nullptr)) ||
            SUCCEEDED(type->GetBlob(MF_MT_GEOMETRIC_APERTURE, reinterpret_cast<UINT8 *>(&area), areaSize, nullptr))) {
            visible.left = area.OffsetX.value;
            visible.top = area.OffsetY.value;
            visible.right = visible.left + area.Area.cx;
            visible.bottom = visible.top + area.Area.cy;
        } else {
            visible = RECT{0, 0, static_cast<LONG>(bufferWidth), static_cast<LONG>(bufferHeight)};
        }
        visible.left = std::clamp<LONG>(visible.left, 0, static_cast<LONG>(bufferWidth));
        visible.top = std::clamp<LONG>(visible.top, 0, static_cast<LONG>(bufferHeight));
        visible.right = std::clamp<LONG>(visible.right, visible.left, static_cast<LONG>(bufferWidth));
        visible.bottom = std::clamp<LONG>(visible.bottom, visible.top, static_cast<LONG>(bufferHeight));
        if (bufferWidth > 0 && bufferHeight > 0) {
            log::info(kTag, "H.264 解码输出 " + std::to_string(visible.right - visible.left) + "×" +
                                std::to_string(visible.bottom - visible.top) + "（缓冲 " + std::to_string(bufferWidth) +
                                "×" + std::to_string(bufferHeight) + "）");
        }
    }

    void refreshOutputInfo() {
        MFT_OUTPUT_STREAM_INFO info{};
        if (FAILED(transform->GetOutputStreamInfo(0, &info))) return;
        // 硬件解码的输出必须是解码器自己的纹理，“也可以由它提供”的一律让它提供。
        const DWORD provides =
            manager ? MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES : MFT_OUTPUT_STREAM_PROVIDES_SAMPLES;
        providesSamples = (info.dwFlags & provides) != 0;
        const auto frameBytes = static_cast<DWORD>(bufferWidth * bufferHeight * 3 / 2);
        outputBufferNeeded = std::max(std::max(static_cast<DWORD>(info.cbSize), frameBytes), kProbeBufferSize);
    }

    bool ensureOutputSample() {
        if (outputSample && outputBufferSize >= outputBufferNeeded) return true;
        outputSample.Reset();
        outputBuffer.Reset();
        outputBufferSize = 0;
        if (SUCCEEDED(MFCreateMemoryBuffer(outputBufferNeeded, &outputBuffer)) && SUCCEEDED(MFCreateSample(&outputSample)) &&
            SUCCEEDED(outputSample->AddBuffer(outputBuffer.Get()))) {
            outputBufferSize = outputBufferNeeded;
            return true;
        }
        outputSample.Reset();
        outputBuffer.Reset();
        return false;
    }

    bool drain(const FrameCallback &onFrame) {
        for (int round = 0; round < kMaxOutputsPerInput; ++round) {
            if (!providesSamples) {
                if (!ensureOutputSample()) return false;
                outputBuffer->SetCurrentLength(0);
            }
            MFT_OUTPUT_DATA_BUFFER output{};
            output.dwStreamID = 0;
            output.pSample = providesSamples ? nullptr : outputSample.Get();
            DWORD status = 0;
            const HRESULT hr = transform->ProcessOutput(0, 1, &output, &status);
            if (output.pEvents != nullptr) output.pEvents->Release();
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return true;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE || hr == MF_E_TRANSFORM_TYPE_NOT_SET) {
                if (!selectOutputType()) {
                    logFailureOnce("协商解码输出格式", hr);
                    return false;
                }
                continue;
            }
            if (FAILED(hr)) {
                logFailureOnce("取解码输出", hr);
                return false;
            }
            if (output.pSample != nullptr) {
                deliver(output.pSample, onFrame);
                if (providesSamples) output.pSample->Release();
            }
        }
        return true;
    }

    /** 输出样本的时间对应哪一帧的标记；对不上（解码器没带回样本时间）时为 INT64_MIN。 */
    int64_t takeTag(IMFSample *sample) {
        LONGLONG time = 0;
        if (FAILED(sample->GetSampleTime(&time))) return INT64_MIN;
        while (!tags.empty() && tags.front().first < time) tags.pop_front();  // 被跳过的帧
        if (tags.empty() || tags.front().first != time) return INT64_MIN;
        const int64_t tag = tags.front().second;
        tags.pop_front();
        return tag;
    }

    /** 输出在显存里时交出纹理；不是（这一段码流显卡解不了，解码器临时改用软件）则返回 false，按系统内存处理。 */
    bool deliverTexture(IMFMediaBuffer *buffer, IMFSample *sample, const FrameCallback &onFrame) {
        ComPtr<IMFDXGIBuffer> dxgiBuffer;
        ComPtr<ID3D11Texture2D> texture;
        UINT slice = 0;
        if (FAILED(buffer->QueryInterface(IID_PPV_ARGS(&dxgiBuffer))) ||
            FAILED(dxgiBuffer->GetResource(IID_PPV_ARGS(&texture))) || FAILED(dxgiBuffer->GetSubresourceIndex(&slice))) {
            if (!loggedMemoryOutput) {
                loggedMemoryOutput = true;
                log::warn(kTag, "显卡解码器的输出不在显存里，这段画面实际由 CPU 解码");
            }
            return false;
        }
        D3D11_TEXTURE2D_DESC desc{};
        texture->GetDesc(&desc);
        Frame frame{};
        frame.texture = texture.Get();
        frame.arraySlice = slice;
        frame.sample = sample;
        frame.bufferWidth = static_cast<int>(desc.Width);
        frame.bufferHeight = static_cast<int>(desc.Height);
        fillVisible(frame);
        frame.tag = takeTag(sample);
        if (frame.visibleWidth > 0 && frame.visibleHeight > 0) onFrame(frame);
        return true;
    }

    void fillVisible(Frame &frame) const {
        frame.visibleLeft = visible.left;
        frame.visibleTop = visible.top;
        frame.visibleWidth = visible.right - visible.left;
        frame.visibleHeight = visible.bottom - visible.top;
    }

    void deliver(IMFSample *sample, const FrameCallback &onFrame) {
        ComPtr<IMFMediaBuffer> buffer;
        if (FAILED(sample->GetBufferByIndex(0, &buffer))) return;
        if (manager && deliverTexture(buffer.Get(), sample, onFrame)) return;
        ComPtr<IMF2DBuffer> buffer2d;
        BYTE *scanline = nullptr;
        LONG pitch = 0;
        DWORD length = 0;
        bool locked2d = false;
        if (SUCCEEDED(buffer.As(&buffer2d)) && SUCCEEDED(buffer2d->Lock2D(&scanline, &pitch))) {
            locked2d = true;
        } else if (SUCCEEDED(buffer->Lock(&scanline, nullptr, &length))) {
            pitch = stride;
        } else {
            return;
        }
        const size_t needed = static_cast<size_t>(std::max<LONG>(pitch, 0)) * bufferHeight * 3 / 2;
        // 负跨度（自底向上）只出现在 RGB 格式，NV12 不会；保险起见跳过。
        if (pitch > 0 && bufferWidth > 0 && bufferHeight > 0 && (locked2d || length >= needed)) {
            Frame frame{};
            frame.data = scanline;
            frame.pitch = static_cast<size_t>(pitch);
            frame.bufferWidth = static_cast<int>(bufferWidth);
            frame.bufferHeight = static_cast<int>(bufferHeight);
            fillVisible(frame);
            frame.tag = takeTag(sample);
            onFrame(frame);
        }
        if (locked2d) {
            buffer2d->Unlock2D();
        } else {
            buffer->Unlock();
        }
    }
};

H264DecoderMf::H264DecoderMf(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}

H264DecoderMf::~H264DecoderMf() = default;

bool H264DecoderMf::hardware() const { return impl_->manager != nullptr; }

const std::string &H264DecoderMf::adapter() const { return impl_->adapter; }

std::unique_ptr<H264DecoderMf> H264DecoderMf::create(ID3D11Device *device) {
    auto impl = std::make_unique<Impl>();
    const std::string adapter = device != nullptr ? describeAdapter(device).name : std::string();
    impl->adapter = adapter;
    if (device != nullptr && !canDecodeH264(device)) {
        log::info(kTag, "显卡 " + adapter + " 不支持 H.264 硬件解码");
        return nullptr;
    }
    impl->transform = activateSyncTransform(MFT_CATEGORY_VIDEO_DECODER, MFVideoFormat_H264, MFVideoFormat_NV12);
    if (!impl->transform) {
        log::warn(kTag, "找不到可用的 H.264 解码器（Media Foundation）");
        return nullptr;
    }
    // 低延迟模式：解码器不为重排攒帧，每送一帧立即输出（我们的码流没有 B 帧）。
    ComPtr<IMFAttributes> attributes;
    if (SUCCEEDED(impl->transform->GetAttributes(&attributes))) attributes->SetUINT32(CODECAPI_AVLowLatencyMode, TRUE);
    if (device != nullptr) {
        UINT32 aware = FALSE;
        HRESULT hr = attributes ? attributes->GetUINT32(MF_SA_D3D11_AWARE, &aware) : E_NOINTERFACE;
        if (SUCCEEDED(hr) && aware == FALSE) hr = E_NOTIMPL;
        if (SUCCEEDED(hr)) hr = createDeviceManager(device, impl->manager);
        if (SUCCEEDED(hr)) {
            hr = impl->transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(impl->manager.Get()));
        }
        if (FAILED(hr)) {
            log::warn(kTag, "解码器不接受显卡 " + adapter + "（" + hresultText(hr) + "）");
            return nullptr;
        }
        ComPtr<IMFAttributes> outputAttributes;
        if (SUCCEEDED(impl->transform->GetOutputStreamAttributes(0, &outputAttributes))) {
            outputAttributes->SetUINT32(MF_SA_MINIMUM_OUTPUT_SAMPLE_COUNT, kMinOutputSamples);
        }
    }
    ComPtr<ICodecAPI> codec;
    if (SUCCEEDED(impl->transform.As(&codec))) {
        VARIANT value{};
        value.vt = VT_BOOL;
        value.boolVal = VARIANT_TRUE;
        codec->SetValue(&CODECAPI_AVLowLatencyMode, &value);
    }
    ComPtr<IMFMediaType> inputType;
    HRESULT hr = MFCreateMediaType(&inputType);
    if (SUCCEEDED(hr)) hr = inputType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    if (SUCCEEDED(hr)) hr = inputType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
    if (SUCCEEDED(hr)) hr = inputType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (SUCCEEDED(hr)) hr = impl->transform->SetInputType(0, inputType.Get(), 0);
    if (FAILED(hr)) {
        log::warn(kTag, "设置 H.264 解码输入格式失败（" + hresultText(hr) + "）");
        return nullptr;
    }
    impl->selectOutputType();
    impl->transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    impl->transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    log::info(kTag, device != nullptr ? "H.264 硬件解码器已创建（Media Foundation，显卡 " + adapter + "）"
                                      : std::string("H.264 软件解码器已创建（Media Foundation 系统自带）"));
    return std::unique_ptr<H264DecoderMf>(new H264DecoderMf(std::move(impl)));
}

bool H264DecoderMf::decode(const uint8_t *data, size_t size, int64_t tag, const FrameCallback &onFrame) {
    Impl &state = *impl_;
    if (size == 0) return true;
    state.tags.emplace_back(state.nextTime, tag);
    while (state.tags.size() > kMaxPendingTags) state.tags.pop_front();
    ComPtr<IMFMediaBuffer> buffer;
    HRESULT hr = MFCreateMemoryBuffer(static_cast<DWORD>(size), &buffer);
    BYTE *target = nullptr;
    if (SUCCEEDED(hr)) hr = buffer->Lock(&target, nullptr, nullptr);
    if (SUCCEEDED(hr)) {
        std::memcpy(target, data, size);
        buffer->Unlock();
        hr = buffer->SetCurrentLength(static_cast<DWORD>(size));
    }
    ComPtr<IMFSample> sample;
    if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
    if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer.Get());
    if (SUCCEEDED(hr)) hr = sample->SetSampleTime(state.nextTime);
    if (SUCCEEDED(hr)) hr = sample->SetSampleDuration(kFrameTicks);
    state.nextTime += kFrameTicks;
    if (FAILED(hr)) {
        state.logFailureOnce("准备解码输入", hr);
        return false;
    }
    hr = state.transform->ProcessInput(0, sample.Get(), 0);
    if (hr == MF_E_NOTACCEPTING) {
        if (!state.drain(onFrame)) return false;
        hr = state.transform->ProcessInput(0, sample.Get(), 0);
    }
    if (FAILED(hr)) {
        state.logFailureOnce("提交解码", hr);
        return false;
    }
    return state.drain(onFrame);
}

void H264DecoderMf::reset() {
    impl_->transform->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
    impl_->tags.clear();
}

}  // namespace gorc::win
