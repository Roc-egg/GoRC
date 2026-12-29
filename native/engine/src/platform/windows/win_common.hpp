// Windows 平台层的公共工具：COM 智能指针与套间、HRESULT 日志文本、Media Foundation 启动与 MFT 查找。
// 只在 platform/windows/ 的源文件中包含。
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mftransform.h>
#include <wrl/client.h>

#include <chrono>
#include <string>

namespace gorc::win {

template <typename T>
using ComPtr = Microsoft::WRL::ComPtr<T>;

/** HRESULT 的十六进制文本（0x8007000E 这样），只用于日志。 */
std::string hresultText(HRESULT hr);

/** 以 0 结尾的 UTF-16 → UTF-8（显示器、显卡、编码器的名称）；空或转换失败时返回空串。 */
std::string toUtf8(const wchar_t *text);

/**
 * 环境变量 GORC_SOFTWARE_CODEC=1：编码与解码都不用显卡。真机上画面异常时，用它一次就能分清是不是硬件编解码的问题。
 * 进程内只读一次。
 */
bool softwareCodecForced();

/**
 * 当前线程进入 COM 多线程套间（MFT 都是 COM 对象），析构时配对退出。
 * 视频采集、编解码都在引擎自己的线程上，进入的总是 MTA；线程已在其他套间时保持原状。
 */
class ComApartment {
public:
    ComApartment();
    ~ComApartment();
    ComApartment(const ComApartment &) = delete;
    ComApartment &operator=(const ComApartment &) = delete;

private:
    bool initialized_ = false;
};

/**
 * Media Foundation 是否可用（首次调用时探测并 MFStartup，进程内不再关闭）。
 * Windows Server 默认不装“媒体基础”，N/KN 版也可能缺失：引擎延迟加载 mfplat.dll，先在这里探测，
 * 缺失时视频接口返回 GORC_ERR_NOT_SUPPORTED，引擎其余功能不受影响。
 */
bool mediaFoundationReady();

/**
 * 找一个同步 MFT（系统自带的编解码器）并激活：category 为 MFT_CATEGORY_VIDEO_ENCODER / DECODER，输入输出为视频子类型。
 * 需要调用线程已进入 COM 套间。找不到返回空。
 */
ComPtr<IMFTransform> activateSyncTransform(const GUID &category, const GUID &inputSubtype, const GUID &outputSubtype);

/** 单调时钟秒（与 macOS 的 CACurrentMediaTime 同义），决定 RTP 时间戳。 */
inline double monotonicSeconds() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace gorc::win
