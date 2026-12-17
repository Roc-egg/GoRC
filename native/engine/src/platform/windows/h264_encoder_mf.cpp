#include "platform/windows/h264_encoder_mf.hpp"

#include "platform/windows/win_common.hpp"

#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <strmif.h>

#include <algorithm>
#include <cstring>
#include <iterator>
#include <string>
#include <vector>

#include "util/log.hpp"
#include "video/annexb.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";
constexpr LONGLONG kTicksPerSecond = 10'000'000;  // Media Foundation 时间单位为 100 ns
/** 一次 ProcessOutput 循环的上限：同步编码每帧只出一帧，防止异常的编码器让循环停不下来。 */
constexpr int kMaxOutputsPerInput = 16;
const std::byte kStartCode[] = {std::byte{0}, std::byte{0}, std::byte{0}, std::byte{1}};

// 可选参数设置失败只记调试日志：不同系统版本、编码器支持的参数不同，缺一个不影响出画面。
void setCodecValue(ICodecAPI *codec, const GUID &key, VARIANT &value, const char *name) {
    const HRESULT hr = codec->SetValue(&key, &value);
    if (FAILED(hr) && log::enabled(log::Level::Debug)) {
        log::debug(kTag, std::string("编码器不支持参数 ") + name + "（" + hresultText(hr) + "）");
    }
}

void setCodecUInt(ICodecAPI *codec, const GUID &key, ULONG number, const char *name) {
    VARIANT value{};
    value.vt = VT_UI4;
    value.ulVal = number;
    setCodecValue(codec, key, value, name);
}

void setCodecBool(ICodecAPI *codec, const GUID &key, bool flag, const char *name) {
    VARIANT value{};
    value.vt = VT_BOOL;
    value.boolVal = flag ? VARIANT_TRUE : VARIANT_FALSE;
    setCodecValue(codec, key, value, name);
}

void appendNal(std::vector<std::byte> &out, const std::vector<uint8_t> &nal) {
    out.insert(out.end(), std::begin(kStartCode), std::end(kStartCode));
    const auto *bytes = reinterpret_cast<const std::byte *>(nal.data());
    out.insert(out.end(), bytes, bytes + nal.size());
}

/** 颜色信息写进媒体类型，编码器据此填 VUI，接收端（包括 macOS 的 VideoToolbox）按 BT.709 limited 还原。 */
void setColorAttributes(IMFMediaType *type) {
    type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709);
    type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
    type->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709);
    type->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709);
}

HRESULT setVideoAttributes(IMFMediaType *type, const GUID &subtype, int width, int height, int fps) {
    HRESULT hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_SUBTYPE, subtype);
    if (SUCCEEDED(hr)) hr = MFSetAttributeSize(type, MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    if (SUCCEEDED(hr)) hr = MFSetAttributeRatio(type, MF_MT_FRAME_RATE, static_cast<UINT32>(fps), 1);
    if (SUCCEEDED(hr)) hr = MFSetAttributeRatio(type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (SUCCEEDED(hr)) setColorAttributes(type);
    return hr;
}

}  // namespace

struct H264EncoderMf::Impl {
    video::EncodedFrameSink sink;
    ComPtr<IMFTransform> transform;
    ComPtr<ICodecAPI> codec;
    ComPtr<IMFSample> outputSample;
    ComPtr<IMFMediaBuffer> outputBuffer;
    DWORD outputBufferSize = 0;
    bool providesSamples = false;
    int width = 0;
    int height = 0;
    int fps = 60;
    std::vector<uint8_t> sps;
    std::vector<uint8_t> pps;
    bool stopped = false;
    bool loggedFailure = false;

    bool configure(int bitrateKbps) {
        const UINT32 bitsPerSecond = static_cast<UINT32>(bitrateKbps) * 1000;
        if (SUCCEEDED(transform.As(&codec))) {
            // 码控、延迟与 GOP 参数在设置媒体类型之前给出：部分编码器只在协商格式时读取。
            setCodecUInt(codec.Get(), CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR, "CBR");
            setCodecUInt(codec.Get(), CODECAPI_AVEncCommonMeanBitRate, bitsPerSecond, "MeanBitRate");
            setCodecBool(codec.Get(), CODECAPI_AVLowLatencyMode, true, "LowLatencyMode");
            // B 帧至少增加一帧延迟（docs/04 §5）。
            setCodecUInt(codec.Get(), CODECAPI_AVEncMPVDefaultBPictureCount, 0, "BPictureCount");
            // GOP 尽量长：只在开始、PLI 与显式请求时出 IDR，避免周期性码率尖峰（与 macOS 端一致）。
            setCodecUInt(codec.Get(), CODECAPI_AVEncMPVGOPSize, static_cast<ULONG>(fps) * 3600, "GOPSize");
        }
        // 编码器要求先设输出类型、再设输入类型。
        ComPtr<IMFMediaType> outputType;
        HRESULT hr = MFCreateMediaType(&outputType);
        if (SUCCEEDED(hr)) hr = setVideoAttributes(outputType.Get(), MFVideoFormat_H264, width, height, fps);
        if (SUCCEEDED(hr)) hr = outputType->SetUINT32(MF_MT_AVG_BITRATE, bitsPerSecond);
        if (SUCCEEDED(hr)) hr = outputType->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High);
        if (SUCCEEDED(hr)) hr = transform->SetOutputType(0, outputType.Get(), 0);
        if (FAILED(hr)) {
            log::warn(kTag, "设置 H.264 输出格式失败（" + hresultText(hr) + "）");
            return false;
        }
        ComPtr<IMFMediaType> inputType;
        hr = MFCreateMediaType(&inputType);
        if (SUCCEEDED(hr)) hr = setVideoAttributes(inputType.Get(), MFVideoFormat_NV12, width, height, fps);
        if (SUCCEEDED(hr)) hr = transform->SetInputType(0, inputType.Get(), 0);
        if (FAILED(hr)) {
            log::warn(kTag, "设置 NV12 输入格式失败（" + hresultText(hr) + "）");
            return false;
        }
        transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        refreshOutputInfo();
        return true;
    }

    void refreshOutputInfo() {
        MFT_OUTPUT_STREAM_INFO info{};
        if (FAILED(transform->GetOutputStreamInfo(0, &info))) return;
        providesSamples = (info.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) != 0;
        if (providesSamples) return;
        // 输出缓冲至少按一帧原始 NV12 留足，极端复杂的关键帧也放得下。
        const DWORD needed = std::max<DWORD>(info.cbSize, static_cast<DWORD>(width * height * 3 / 2));
        if (outputSample && needed <= outputBufferSize) return;
        outputSample.Reset();
        outputBuffer.Reset();
        outputBufferSize = 0;
        if (SUCCEEDED(MFCreateMemoryBuffer(needed, &outputBuffer)) && SUCCEEDED(MFCreateSample(&outputSample)) &&
            SUCCEEDED(outputSample->AddBuffer(outputBuffer.Get()))) {
            outputBufferSize = needed;
        } else {
            outputSample.Reset();
            outputBuffer.Reset();
        }
    }

    void logFailureOnce(const char *what, HRESULT hr) {
        if (loggedFailure) return;
        loggedFailure = true;
        log::warn(kTag, std::string(what) + "失败（" + hresultText(hr) + "），后续同类错误不再记录");
    }

    void drain() {
        for (int round = 0; round < kMaxOutputsPerInput && !stopped; ++round) {
            if (!providesSamples) {
                if (!outputSample) return;
                outputBuffer->SetCurrentLength(0);
            }
            MFT_OUTPUT_DATA_BUFFER output{};
            output.dwStreamID = 0;
            output.pSample = providesSamples ? nullptr : outputSample.Get();
            DWORD status = 0;
            const HRESULT hr = transform->ProcessOutput(0, 1, &output, &status);
            if (output.pEvents != nullptr) output.pEvents->Release();
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                ComPtr<IMFMediaType> type;
                HRESULT changed = transform->GetOutputAvailableType(0, 0, &type);
                if (SUCCEEDED(changed)) changed = transform->SetOutputType(0, type.Get(), 0);
                if (FAILED(changed)) {
                    logFailureOnce("重新协商编码输出格式", changed);
                    return;
                }
                refreshOutputInfo();
                continue;
            }
            if (FAILED(hr)) {
                logFailureOnce("取编码输出", hr);
                return;
            }
            if (output.pSample != nullptr) {
                deliver(output.pSample);
                if (providesSamples) output.pSample->Release();
            }
        }
    }

    void deliver(IMFSample *sample) {
        ComPtr<IMFMediaBuffer> buffer;
        if (FAILED(sample->ConvertToContiguousBuffer(&buffer))) return;
        BYTE *data = nullptr;
        DWORD length = 0;
        if (FAILED(buffer->Lock(&data, nullptr, &length))) return;
        const auto nals = video::splitAnnexB(data, length);
        bool keyframe = false;
        bool hasSps = false;
        bool hasPps = false;
        for (const video::NalUnit &nal : nals) {
            switch (nal.type()) {
                case video::kNalIdr:
                    keyframe = true;
                    break;
                case video::kNalSps:
                    sps.assign(nal.data, nal.data + nal.size);
                    hasSps = true;
                    break;
                case video::kNalPps:
                    pps.assign(nal.data, nal.data + nal.size);
                    hasPps = true;
                    break;
                default:
                    break;
            }
        }
        std::vector<std::byte> frame;
        frame.reserve(length + sps.size() + pps.size() + 8);
        // 有的编码器只在第一个 IDR 前输出参数集；之后的关键帧补上缓存的 SPS/PPS，接收端中途起播也能解码。
        if (keyframe && !(hasSps && hasPps) && !sps.empty() && !pps.empty()) {
            appendNal(frame, sps);
            appendNal(frame, pps);
        }
        const auto *bytes = reinterpret_cast<const std::byte *>(data);
        frame.insert(frame.end(), bytes, bytes + length);
        buffer->Unlock();
        if (nals.empty()) return;
        LONGLONG time = 0;
        sample->GetSampleTime(&time);
        sink(std::move(frame), static_cast<double>(time) / static_cast<double>(kTicksPerSecond), keyframe);
    }
};

H264EncoderMf::H264EncoderMf(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}

H264EncoderMf::~H264EncoderMf() { stop(); }

std::unique_ptr<H264EncoderMf> H264EncoderMf::create(int width, int height, int fps, int bitrateKbps,
                                                     video::EncodedFrameSink sink) {
    auto impl = std::make_unique<Impl>();
    impl->sink = std::move(sink);
    impl->width = width;
    impl->height = height;
    impl->fps = std::max(1, fps);
    impl->transform = activateSyncTransform(MFT_CATEGORY_VIDEO_ENCODER, MFVideoFormat_NV12, MFVideoFormat_H264);
    if (!impl->transform) {
        log::warn(kTag, "找不到可用的 H.264 编码器（Media Foundation）");
        return nullptr;
    }
    if (!impl->configure(bitrateKbps)) return nullptr;
    log::info(kTag, "H.264 编码器已创建（Media Foundation，" + std::to_string(width) + "×" + std::to_string(height) + "，" +
                        std::to_string(fps) + " fps，" + std::to_string(bitrateKbps) + " kbps）");
    return std::unique_ptr<H264EncoderMf>(new H264EncoderMf(std::move(impl)));
}

void H264EncoderMf::encode(const uint8_t *luma, size_t lumaPitch, const uint8_t *chroma, size_t chromaPitch,
                           double timestampSeconds, bool forceKeyframe) {
    Impl &state = *impl_;
    if (state.stopped || !state.transform) return;
    const auto width = static_cast<size_t>(state.width);
    const auto height = static_cast<size_t>(state.height);
    const auto frameBytes = static_cast<DWORD>(width * height * 3 / 2);
    // 每帧新建输入缓冲：同步编码器在 ProcessInput 之后可能仍引用输入样本，复用需要额外的归还判断。
    ComPtr<IMFMediaBuffer> buffer;
    HRESULT hr = MFCreateMemoryBuffer(frameBytes, &buffer);
    BYTE *data = nullptr;
    if (SUCCEEDED(hr)) hr = buffer->Lock(&data, nullptr, nullptr);
    if (SUCCEEDED(hr)) {
        for (size_t row = 0; row < height; ++row) std::memcpy(data + row * width, luma + row * lumaPitch, width);
        uint8_t *uv = data + width * height;
        for (size_t row = 0; row < height / 2; ++row) std::memcpy(uv + row * width, chroma + row * chromaPitch, width);
        buffer->Unlock();
        hr = buffer->SetCurrentLength(frameBytes);
    }
    ComPtr<IMFSample> sample;
    if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
    if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer.Get());
    if (SUCCEEDED(hr)) hr = sample->SetSampleTime(static_cast<LONGLONG>(timestampSeconds * static_cast<double>(kTicksPerSecond)));
    if (SUCCEEDED(hr)) hr = sample->SetSampleDuration(kTicksPerSecond / state.fps);
    if (FAILED(hr)) {
        state.logFailureOnce("准备编码输入", hr);
        return;
    }
    if (forceKeyframe && state.codec) setCodecUInt(state.codec.Get(), CODECAPI_AVEncVideoForceKeyFrame, 1, "ForceKeyFrame");
    hr = state.transform->ProcessInput(0, sample.Get(), 0);
    if (hr == MF_E_NOTACCEPTING) {
        state.drain();
        hr = state.transform->ProcessInput(0, sample.Get(), 0);
    }
    if (FAILED(hr)) {
        state.logFailureOnce("提交编码", hr);
        return;
    }
    state.drain();
}

bool H264EncoderMf::setBitrate(int bitrateKbps) {
    Impl &state = *impl_;
    if (state.stopped || !state.codec) return false;
    VARIANT value{};
    value.vt = VT_UI4;
    value.ulVal = static_cast<ULONG>(bitrateKbps) * 1000;
    const HRESULT hr = state.codec->SetValue(&CODECAPI_AVEncCommonMeanBitRate, &value);
    if (FAILED(hr)) {
        log::info(kTag, "编码器不支持编码中改码率（" + hresultText(hr) + "），按新码率重建");
        return false;
    }
    return true;
}

void H264EncoderMf::stop() {
    Impl &state = *impl_;
    if (state.stopped) return;
    state.stopped = true;
    if (state.transform) {
        state.transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        state.transform->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
    }
    state.outputSample.Reset();
    state.outputBuffer.Reset();
    state.codec.Reset();
    state.transform.Reset();
}

}  // namespace gorc::win
