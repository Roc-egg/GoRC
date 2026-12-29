#include "platform/windows/win_common.hpp"

#include <mfapi.h>

#include <cstdio>
#include <iterator>

#include "util/log.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";

}  // namespace

std::string hresultText(HRESULT hr) {
    char text[16];
    std::snprintf(text, sizeof(text), "0x%08lX", static_cast<unsigned long>(hr));
    return text;
}

std::string toUtf8(const wchar_t *text) {
    if (text == nullptr) return {};
    const int size = WideCharToMultiByte(CP_UTF8, 0, text, -1, nullptr, 0, nullptr, nullptr);
    if (size <= 1) return {};
    std::string result(static_cast<size_t>(size), '\0');
    WideCharToMultiByte(CP_UTF8, 0, text, -1, result.data(), size, nullptr, nullptr);
    result.resize(static_cast<size_t>(size - 1));
    return result;
}

bool softwareCodecForced() {
    static const bool forced = [] {
        wchar_t value[8] = {};
        const DWORD length = GetEnvironmentVariableW(L"GORC_SOFTWARE_CODEC", value, static_cast<DWORD>(std::size(value)));
        const bool on = length > 0 && !(length == 1 && value[0] == L'0');
        if (on) log::info(kTag, "已设置 GORC_SOFTWARE_CODEC：编码与解码都不用显卡");
        return on;
    }();
    return forced;
}

ComApartment::ComApartment() {
    const HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    // RPC_E_CHANGED_MODE：线程已在单线程套间（例如被宿主初始化过），照常可用，但不归我们退出。
    initialized_ = SUCCEEDED(hr);
}

ComApartment::~ComApartment() {
    if (initialized_) CoUninitialize();
}

bool mediaFoundationReady() {
    static const bool ready = [] {
        // 只从系统目录探测，不受当前目录里同名 DLL 影响；这个引用不释放，延迟加载会直接复用。
        if (LoadLibraryExW(L"mfplat.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32) == nullptr) {
            log::warn(kTag, "系统缺少 Media Foundation（mfplat.dll），视频不可用");
            return false;
        }
        const HRESULT hr = MFStartup(MF_VERSION, MFSTARTUP_NOSOCKET);
        if (FAILED(hr)) {
            log::warn(kTag, "Media Foundation 启动失败（" + hresultText(hr) + "）");
            return false;
        }
        return true;
    }();
    return ready;
}

ComPtr<IMFTransform> activateSyncTransform(const GUID &category, const GUID &inputSubtype, const GUID &outputSubtype) {
    MFT_REGISTER_TYPE_INFO input{MFMediaType_Video, inputSubtype};
    MFT_REGISTER_TYPE_INFO output{MFMediaType_Video, outputSubtype};
    IMFActivate **activates = nullptr;
    UINT32 count = 0;
    // 只要同步 MFT：系统自带的 H.264 编解码器都是同步的，处理流程简单、延迟可控。
    // 解码器给了 D3D11 设备就走显卡（h264_decoder_mf.cpp）；硬件编码器是异步的，另行查找（h264_encoder_hw.cpp）。
    const HRESULT hr = MFTEnumEx(category, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER,
                                 &input, &output, &activates, &count);
    ComPtr<IMFTransform> transform;
    if (FAILED(hr)) {
        log::warn(kTag, "枚举 Media Foundation 编解码器失败（" + hresultText(hr) + "）");
        return transform;
    }
    for (UINT32 i = 0; i < count; ++i) {
        if (!transform && FAILED(activates[i]->ActivateObject(IID_PPV_ARGS(&transform)))) transform.Reset();
        activates[i]->Release();
    }
    CoTaskMemFree(activates);
    return transform;
}

}  // namespace gorc::win
