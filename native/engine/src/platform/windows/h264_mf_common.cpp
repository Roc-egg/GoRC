#include "platform/windows/h264_mf_common.hpp"

#include <codecapi.h>
#include <mfapi.h>

#include <iterator>
#include <string>
#include <utility>

#include "util/log.hpp"
#include "video/annexb.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";
constexpr uint8_t kNalFiller = 12;
const std::byte kStartCode[] = {std::byte{0}, std::byte{0}, std::byte{0}, std::byte{1}};

bool setCodecValue(ICodecAPI *codec, const GUID &key, VARIANT &value, const char *name) {
    if (codec == nullptr) return false;
    const HRESULT hr = codec->SetValue(&key, &value);
    if (FAILED(hr) && log::enabled(log::Level::Debug)) {
        log::debug(kTag, std::string("编码器不支持参数 ") + name + "（" + hresultText(hr) + "）");
    }
    return SUCCEEDED(hr);
}

void appendNal(std::vector<std::byte> &out, const uint8_t *data, size_t size) {
    out.insert(out.end(), std::begin(kStartCode), std::end(kStartCode));
    const auto *bytes = reinterpret_cast<const std::byte *>(data);
    out.insert(out.end(), bytes, bytes + size);
}

}  // namespace

bool setCodecUInt(ICodecAPI *codec, const GUID &key, ULONG number, const char *name) {
    VARIANT value{};
    value.vt = VT_UI4;
    value.ulVal = number;
    return setCodecValue(codec, key, value, name);
}

bool setCodecBool(ICodecAPI *codec, const GUID &key, bool flag, const char *name) {
    VARIANT value{};
    value.vt = VT_BOOL;
    value.boolVal = flag ? VARIANT_TRUE : VARIANT_FALSE;
    return setCodecValue(codec, key, value, name);
}

HRESULT createVideoType(const GUID &subtype, int width, int height, int fps, ComPtr<IMFMediaType> &type) {
    HRESULT hr = MFCreateMediaType(&type);
    if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_SUBTYPE, subtype);
    if (SUCCEEDED(hr)) {
        hr = MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    }
    if (SUCCEEDED(hr)) hr = MFSetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, static_cast<UINT32>(fps), 1);
    if (SUCCEEDED(hr)) hr = MFSetAttributeRatio(type.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (FAILED(hr)) return hr;
    type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709);
    type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
    type->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709);
    type->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709);
    return hr;
}

HRESULT createDeviceManager(ID3D11Device *device, ComPtr<IMFDXGIDeviceManager> &manager) {
    UINT token = 0;
    HRESULT hr = MFCreateDXGIDeviceManager(&token, &manager);
    if (SUCCEEDED(hr)) hr = manager->ResetDevice(device, token);
    if (FAILED(hr)) manager.Reset();
    return hr;
}

void EncodedFrameBuilder::seed(IMFMediaType *outputType) {
    UINT32 size = 0;
    if (outputType == nullptr || FAILED(outputType->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &size)) || size == 0) return;
    std::vector<uint8_t> header(size);
    if (FAILED(outputType->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, header.data(), size, nullptr))) return;
    std::vector<Nal> sps;
    std::vector<Nal> pps;
    for (const video::NalUnit &nal : video::splitAnnexB(header.data(), header.size())) {
        if (nal.type() == video::kNalSps) sps.emplace_back(nal.data, nal.data + nal.size);
        if (nal.type() == video::kNalPps) pps.emplace_back(nal.data, nal.data + nal.size);
    }
    if (sps.empty() || pps.empty()) return;
    sps_ = std::move(sps);
    pps_ = std::move(pps);
}

bool EncodedFrameBuilder::build(IMFSample *sample, std::vector<std::byte> &frame, bool &keyframe) {
    frame.clear();
    keyframe = false;
    ComPtr<IMFMediaBuffer> buffer;
    if (FAILED(sample->ConvertToContiguousBuffer(&buffer))) return false;
    BYTE *data = nullptr;
    DWORD length = 0;
    if (FAILED(buffer->Lock(&data, nullptr, &length))) return false;
    std::vector<Nal> sps;
    std::vector<Nal> pps;
    std::vector<video::NalUnit> rest;
    bool hasSlice = false;
    for (const video::NalUnit &nal : video::splitAnnexB(data, length)) {
        switch (nal.type()) {
            case video::kNalSps:
                sps.emplace_back(nal.data, nal.data + nal.size);
                break;
            case video::kNalPps:
                pps.emplace_back(nal.data, nal.data + nal.size);
                break;
            case video::kNalAud:
            case kNalFiller:
                break;
            default:
                if (nal.type() == video::kNalIdr) keyframe = true;
                if (nal.type() == video::kNalIdr || nal.type() == video::kNalSlice) hasSlice = true;
                rest.push_back(nal);
                break;
        }
    }
    if (!sps.empty()) sps_ = std::move(sps);
    if (!pps.empty()) pps_ = std::move(pps);
    const bool complete = hasSlice && (!keyframe || (!sps_.empty() && !pps_.empty()));
    if (complete) {
        size_t size = 0;
        if (keyframe) {
            for (const Nal &nal : sps_) size += nal.size() + sizeof(kStartCode);
            for (const Nal &nal : pps_) size += nal.size() + sizeof(kStartCode);
        }
        for (const video::NalUnit &nal : rest) size += nal.size + sizeof(kStartCode);
        frame.reserve(size);
        if (keyframe) {
            for (const Nal &nal : sps_) appendNal(frame, nal.data(), nal.size());
            for (const Nal &nal : pps_) appendNal(frame, nal.data(), nal.size());
        }
        for (const video::NalUnit &nal : rest) appendNal(frame, nal.data, nal.size);
    }
    buffer->Unlock();
    return complete;
}

}  // namespace gorc::win
