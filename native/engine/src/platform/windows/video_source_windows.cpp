// Windows 视频源（docs/02 §3.5、docs/04 §7）：DXGI 桌面复制采集主显示器，或合成测试画面；都交给 Media Foundation 编码。
//
// 屏幕采集流程（引擎自己的采集线程上）：
//   AcquireNextFrame → 复制到“干净”纹理 → 复制到可 GDI 绘制的纹理并画上光标 → D3D11 视频处理器缩放并转 NV12
//   → 显卡的 H.264 编码器（画面一直在显存里）；没有可用的硬件编码器时读回系统内存，用系统自带的软件编码器。
// - 硬件编码器（h264_encoder_hw）还在忙时不提交，等它收得下再取当时最新的画面，不让旧画面排队。它出故障时先重建一次，
//   仍然不行就在这次采集里改用软件编码，换编码器后的第一帧是关键帧，对方只会看到一次很短的停顿。
// - 变化驱动：桌面复制只在画面或光标变化时给帧；按目标帧率限速，静止时用最后一帧每秒重编一次保活，
//   收到关键帧请求时立即重编，接收端随时可以起播。
// - 光标：桌面复制的画面不含光标。主控端声明自己绘制光标（docs/04 §7 光标分离）之前用 GDI 画进画面，
//   之后（showCursor 关闭）不画，光标移动也不触发重编。
// - 桌面切换（UAC 安全桌面、锁屏）、分辨率变化、全屏独占程序会让复制失效（ACCESS_LOST）：重新打开，
//   尺寸变了就重建转换与编码器（新关键帧带新的 SPS，接收端自动跟上）。
// - 显卡不支持视频处理器时退回 CPU 缩放与颜色转换（就近采样），保证虚拟机等环境也能出画面。
// - 多显示器（docs/04 §7）：selectDisplay 记下要采集的显示器（\\.\DISPLAYn 的 n），采集线程重开桌面复制选中对应的输出，
//   下一帧为关键帧；那块显示器不在了时采集主显示器。
// - 推流中调整参数（画质档位）：configure 只记下新参数，采集线程在下一轮循环开始时应用——尺寸变化只重建缩放转换与编码器
//   （桌面画面的副本保留，静止画面也能立即按新尺寸重编），帧率变化重建编码器，只改码率时直接改编码器。
// 不需要系统授权；以管理员身份运行的程序窗口照常能采到，但 UAC 安全桌面要靠 V1.x 的 SYSTEM 服务（docs/02 §3.5）。
#include "platform/windows/win_common.hpp"

#include <d3d11.h>
#include <dxgi1_2.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <future>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"
#include "platform/windows/d3d11_video.hpp"
#include "platform/windows/display_windows.hpp"
#include "platform/windows/h264_encoder_hw.hpp"
#include "platform/windows/h264_encoder_mf.hpp"
#include "util/log.hpp"
#include "video/display.hpp"
#include "video/frame_size.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::windows {
namespace {

using gorc::win::ComPtr;
using gorc::win::H264EncoderHw;
using gorc::win::H264EncoderMf;
using gorc::win::monotonicSeconds;

constexpr const char *kTag = "video";
/** 静止画面保活间隔与关键帧请求的最快响应（与 macOS 端一致）。 */
constexpr double kKeepaliveInterval = 1.0;
constexpr double kKeyframeResponse = 0.05;
/** 桌面复制等待新帧的最长时间：决定保活与关键帧请求的响应粒度。 */
constexpr UINT kIdleTimeoutMillis = 50;
/** 桌面复制打不开时（安全桌面、显示模式切换中）的重试间隔。 */
constexpr auto kReopenDelay = std::chrono::milliseconds(200);
/** 启动采集线程的最长等待（枚举显示器、创建设备与编码器）。 */
constexpr auto kStartTimeout = std::chrono::seconds(10);
/** 硬件编码器在这么多次故障（自检不过、运行中不再输出）之后不再尝试；正常工作一段时间后重新计数。 */
constexpr int kMaxHardwareFailures = 2;
constexpr double kHardwareHealthySeconds = 30.0;

/**
 * CPU 兜底：BGRA → NV12（BT.709 limited），就近采样缩放，色度取 2×2 块的平均。
 * 只在显卡视频处理器不可用时使用，画质与性能都不如 GPU 路径。
 */
void convertBgraToNv12(const uint8_t *source, size_t sourcePitch, int sourceWidth, int sourceHeight, uint8_t *luma,
                       uint8_t *chroma, int width, int height) {
    auto sample = [&](int x, int y) {
        const int sx = static_cast<int>(static_cast<int64_t>(x) * sourceWidth / width);
        const int sy = static_cast<int>(static_cast<int64_t>(y) * sourceHeight / height);
        return source + static_cast<size_t>(sy) * sourcePitch + static_cast<size_t>(sx) * 4;
    };
    for (int y = 0; y < height; ++y) {
        uint8_t *row = luma + static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width; ++x) {
            const uint8_t *pixel = sample(x, y);
            const int value = (47 * pixel[2] + 157 * pixel[1] + 16 * pixel[0] + 128) / 256 + 16;
            row[x] = static_cast<uint8_t>(std::clamp(value, 0, 255));
        }
    }
    for (int y = 0; y < height / 2; ++y) {
        uint8_t *row = chroma + static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width / 2; ++x) {
            int red = 0;
            int green = 0;
            int blue = 0;
            for (int dy = 0; dy < 2; ++dy) {
                for (int dx = 0; dx < 2; ++dx) {
                    const uint8_t *pixel = sample(x * 2 + dx, y * 2 + dy);
                    blue += pixel[0];
                    green += pixel[1];
                    red += pixel[2];
                }
            }
            red /= 4;
            green /= 4;
            blue /= 4;
            const int cb = (-26 * red - 87 * green + 112 * blue) / 256 + 128;
            const int cr = (112 * red - 102 * green - 10 * blue) / 256 + 128;
            row[x * 2] = static_cast<uint8_t>(std::clamp(cb, 0, 255));
            row[x * 2 + 1] = static_cast<uint8_t>(std::clamp(cr, 0, 255));
        }
    }
}

/** 采集线程启动结果：启动方等待，超时后线程仍可能写入，所以共享持有。 */
using StartPromise = std::shared_ptr<std::promise<int>>;

}  // namespace

// ---- 屏幕采集 ------------------------------------------------------------------------------------

class ScreenSource final : public EncodedVideoSource {
public:
    ScreenSource(const SenderOptions &options, EncodedFrameSink sink) : sink_(std::move(sink)), options_(options) {}
    ~ScreenSource() override { stop(); }

    int start() {
        auto ready = std::make_shared<std::promise<int>>();
        std::future<int> result = ready->get_future();
        thread_ = std::thread([this, ready] { run(ready); });
        if (result.wait_for(kStartTimeout) != std::future_status::ready) {
            log::warn(kTag, "启动屏幕采集超时");
            stop();
            return GORC_ERR_TIMEOUT;
        }
        const int code = result.get();
        if (code != GORC_OK) stop();
        return code;
    }

    void requestKeyframe() override { keyframeRequested_.store(true); }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(pendingMutex_);
        pending_ = options;
    }

    int selectDisplay(int64_t displayId) override {
        RECT rect{};
        if (!gorc::win::findMonitor(displayId, rect)) return GORC_ERR_NOT_FOUND;
        std::lock_guard<std::mutex> lock(pendingMutex_);
        pendingDisplay_ = displayId;
        return GORC_OK;
    }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(stateMutex_);
        return state_;
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        if (!thread_.joinable()) return;
        if (thread_.get_id() == std::this_thread::get_id()) {
            thread_.detach();
        } else {
            thread_.join();
        }
    }

private:
    void run(const StartPromise &ready) {
        gorc::win::ComApartment apartment;
        const int code = openCapture();
        ready->set_value(code);
        if (code == GORC_OK) loop();
        // 线程里创建的 COM 与 D3D 对象都在线程里释放。
        stopEncoders();
        releaseCapture();
    }

    /** 找主显示器所在的显卡与输出，建设备、桌面复制、转换纹理；编码器参数不变时复用。 */
    int openCapture() {
        releaseCapture();
        ComPtr<IDXGIFactory1> factory;
        HRESULT hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
        if (FAILED(hr)) {
            log::warn(kTag, "创建 DXGI 工厂失败（" + gorc::win::hresultText(hr) + "）");
            return GORC_ERR_INTERNAL;
        }
        // 选要采集的输出：指定的显示器（\\.\DISPLAYn），没有指定或它已不在时用主显示器，再不行用第一块。
        // 输入注入按同一个显示器 id 映射坐标（input_windows.cpp）。
        const HMONITOR primary = MonitorFromPoint(POINT{0, 0}, MONITOR_DEFAULTTOPRIMARY);
        ComPtr<IDXGIAdapter1> chosenAdapter;
        ComPtr<IDXGIOutput> chosenOutput;
        int chosenRank = 0;  // 3 指定的显示器，2 主显示器，1 其他
        ComPtr<IDXGIAdapter1> adapter;
        for (UINT a = 0; factory->EnumAdapters1(a, &adapter) != DXGI_ERROR_NOT_FOUND; ++a) {
            ComPtr<IDXGIOutput> output;
            for (UINT o = 0; adapter->EnumOutputs(o, &output) != DXGI_ERROR_NOT_FOUND; ++o) {
                DXGI_OUTPUT_DESC desc{};
                if (SUCCEEDED(output->GetDesc(&desc)) && desc.AttachedToDesktop) {
                    const bool wanted =
                        targetDisplay_ != 0 && gorc::win::displayIdFromDeviceName(desc.DeviceName) == targetDisplay_;
                    const int rank = wanted ? 3 : (desc.Monitor == primary ? 2 : 1);
                    if (rank > chosenRank) {
                        chosenAdapter = adapter;
                        chosenOutput = output;
                        chosenRank = rank;
                    }
                }
                output.Reset();
            }
            adapter.Reset();
        }
        if (!chosenOutput) {
            log::warn(kTag, "找不到可采集的显示器");
            return GORC_ERR_NOT_FOUND;
        }
        DXGI_OUTPUT_DESC outputDesc{};
        chosenOutput->GetDesc(&outputDesc);
        outputOrigin_ = POINT{outputDesc.DesktopCoordinates.left, outputDesc.DesktopCoordinates.top};

        hr = gorc::win::createVideoDevice(chosenAdapter.Get(), device_, context_);
        if (FAILED(hr)) {
            log::warn(kTag, "创建 D3D11 设备失败（" + gorc::win::hresultText(hr) + "）");
            return GORC_ERR_INTERNAL;
        }
        DXGI_ADAPTER_DESC1 adapterDesc{};
        if (SUCCEEDED(chosenAdapter->GetDesc1(&adapterDesc)) &&
            (adapterDesc.AdapterLuid.LowPart != adapterLuid_.LowPart || adapterDesc.AdapterLuid.HighPart != adapterLuid_.HighPart)) {
            // 换到另一块显卡上的显示器：那块显卡好不好用与之前的故障无关，正在用的软件编码器也不再留着，重新选一次。
            adapterLuid_ = adapterDesc.AdapterLuid;
            hardwareFailures_ = 0;
            gpuBlitFailed_ = false;
            stopEncoders();
        }
        ComPtr<IDXGIOutput1> output1;
        hr = chosenOutput.As(&output1);
        if (SUCCEEDED(hr)) hr = output1->DuplicateOutput(device_.Get(), &duplication_);
        if (FAILED(hr)) {
            // E_ACCESSDENIED：当前是安全桌面（UAC、锁屏）；NOT_CURRENTLY_AVAILABLE：同时复制的程序太多。
            log::warn(kTag, "打开桌面复制失败（" + gorc::win::hresultText(hr) + "）");
            return hr == E_ACCESSDENIED ? GORC_ERR_PERMISSION_DENIED : GORC_ERR_INTERNAL;
        }
        DXGI_OUTDUPL_DESC duplicationDesc{};
        duplication_->GetDesc(&duplicationDesc);
        if (duplicationDesc.Rotation != DXGI_MODE_ROTATION_IDENTITY && duplicationDesc.Rotation != DXGI_MODE_ROTATION_UNSPECIFIED) {
            log::warn(kTag, "主显示器是旋转（竖屏）模式，画面方向暂未校正");
        }
        sourceWidth_ = static_cast<int>(duplicationDesc.ModeDesc.Width);
        sourceHeight_ = static_cast<int>(duplicationDesc.ModeDesc.Height);
        // 桌面复制有时不报告刷新率（分子或分母为 0），按默认值处理。
        const DXGI_RATIONAL rate = duplicationDesc.ModeDesc.RefreshRate;
        refreshRate_ = kDefaultRefreshRate;
        if (rate.Numerator != 0 && rate.Denominator != 0) {
            const long refresh = std::lround(static_cast<double>(rate.Numerator) / static_cast<double>(rate.Denominator));
            if (refresh > 0) refreshRate_ = static_cast<int>(refresh);
        }
        int width = 0;
        int height = 0;
        fitSize(sourceWidth_, sourceHeight_, options_.maxLongSide, width, height);
        if (!createSourceTextures()) return GORC_ERR_INTERNAL;
        const int prepared = prepareOutput(width, height);
        if (prepared != GORC_OK) return prepared;
        hasImage_ = false;
        dirty_ = false;
        publishState();
        log::info(kTag, "屏幕采集已开始（主显示器 " + std::to_string(sourceWidth_) + "×" + std::to_string(sourceHeight_) +
                            " @" + std::to_string(refreshRate_) + " Hz → " + std::to_string(width) + "×" +
                            std::to_string(height) + "，" + (gpuConvert_ ? "GPU 转换" : "CPU 转换") + "，" +
                            (hardware_ ? "硬件编码" : "软件编码") + "）");
        return GORC_OK;
    }

    /** 源尺寸的纹理：桌面复制画面的副本，以及画上光标后送转换的那一份。 */
    bool createSourceTextures() {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(sourceWidth_);
        desc.Height = static_cast<UINT>(sourceHeight_);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        HRESULT hr = device_->CreateTexture2D(&desc, nullptr, &clean_);
        // 画光标的纹理要能取 GDI 设备上下文（IDXGISurface1::GetDC）。
        desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        desc.MiscFlags = D3D11_RESOURCE_MISC_GDI_COMPATIBLE;
        if (SUCCEEDED(hr)) hr = device_->CreateTexture2D(&desc, nullptr, &composed_);
        if (FAILED(hr)) {
            log::warn(kTag, "创建采集纹理失败（" + gorc::win::hresultText(hr) + "）");
            return false;
        }
        return true;
    }

    /**
     * 按输出尺寸备好转换与编码：显卡视频处理器转 NV12，优先交给硬件编码器，不行就读回来用软件编码。
     * 参数都没变时什么也不做；源纹理里的画面不受影响。返回 GORC_ERR_NOT_SUPPORTED 表示编码器建不起来（不会自己好）。
     */
    int prepareOutput(int width, int height) {
        gpuConvert_ = !gpuBlitFailed_ && configureBlitter(width, height);
        if (!ensureEncoder(width, height)) return GORC_ERR_NOT_SUPPORTED;
        if (encoder_ && !readback_ && !createReadback(width, height)) return GORC_ERR_INTERNAL;
        return GORC_OK;
    }

    bool configureBlitter(int width, int height) {
        if (!blitter_) blitter_ = std::make_unique<gorc::win::VideoBlitter>(device_.Get(), context_.Get());
        return blitter_->configure(static_cast<UINT>(sourceWidth_), static_cast<UINT>(sourceHeight_),
                                   DXGI_FORMAT_B8G8R8A8_UNORM, static_cast<UINT>(width), static_cast<UINT>(height),
                                   DXGI_FORMAT_NV12);
    }

    /** 软件编码的输入：显卡转好的 NV12 读回系统内存；显卡做不了转换时改为读回桌面画面、在 CPU 上转。 */
    bool createReadback(int width, int height) {
        releaseReadback();
        if (gpuConvert_) {
            D3D11_TEXTURE2D_DESC desc{};
            desc.Width = static_cast<UINT>(width);
            desc.Height = static_cast<UINT>(height);
            desc.MipLevels = 1;
            desc.ArraySize = 1;
            desc.Format = DXGI_FORMAT_NV12;
            desc.SampleDesc.Count = 1;
            desc.Usage = D3D11_USAGE_DEFAULT;
            desc.BindFlags = D3D11_BIND_RENDER_TARGET;
            HRESULT hr = device_->CreateTexture2D(&desc, nullptr, &nv12_);
            desc.Usage = D3D11_USAGE_STAGING;
            desc.BindFlags = 0;
            desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            if (SUCCEEDED(hr)) hr = device_->CreateTexture2D(&desc, nullptr, &readback_);
            if (SUCCEEDED(hr)) return true;
            log::info(kTag, "显卡不支持 NV12 输出纹理（" + gorc::win::hresultText(hr) + "），改用 CPU 转换");
            gpuBlitFailed_ = true;
        }
        return enableCpuConversion(width, height);
    }

    void releaseReadback() {
        nv12_.Reset();
        readback_.Reset();
        cpuFrame_.clear();
    }

    /** CPU 转换路径：整幅桌面读回系统内存，在 CPU 上缩放并转 NV12。 */
    bool enableCpuConversion(int width, int height) {
        gpuConvert_ = false;
        releaseReadback();
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(sourceWidth_);
        desc.Height = static_cast<UINT>(sourceHeight_);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_STAGING;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        const HRESULT hr = device_->CreateTexture2D(&desc, nullptr, &readback_);
        if (FAILED(hr)) {
            log::warn(kTag, "创建读回纹理失败（" + gorc::win::hresultText(hr) + "）");
            return false;
        }
        cpuFrame_.resize(static_cast<size_t>(width) * static_cast<size_t>(height) * 3 / 2);
        return true;
    }

    /**
     * 让编码器符合当前参数：尺寸与帧率都没变时只在需要时改码率（编码器不支持动态改码率才重建），
     * 否则重建并请求关键帧。返回 false 表示软件编码器也建不起来（不会自己好，采集线程随之结束）。
     */
    bool ensureEncoder(int width, int height) {
        // 硬件编码器只收显卡转好的纹理；显卡转不了时只能用软件编码。
        const bool usable = hardware_ ? gpuConvert_ && !hardware_->failed() : encoder_ != nullptr;
        if (usable && width == encodedWidth_ && height == encodedHeight_ && options_.fps == encodedFps_) {
            if (options_.bitrateKbps == encodedBitrate_) return true;
            if (hardware_ ? hardware_->setBitrate(options_.bitrateKbps) : encoder_->setBitrate(options_.bitrateKbps)) {
                encodedBitrate_ = options_.bitrateKbps;
                return true;
            }
        }
        // 先停掉旧的再建新的：显卡同时能开的编码会话有限，先建会占不到。
        stopEncoders();
        releaseReadback();
        if (gpuConvert_ && hardwareFailures_ < kMaxHardwareFailures && !gorc::win::softwareCodecForced()) {
            hardware_ = H264EncoderHw::create(device_.Get(), width, height, options_.fps, options_.bitrateKbps, sink_);
            hardwareSince_ = monotonicSeconds();
            if (!hardware_) noteHardwareFailure();
        }
        if (!hardware_) {
            encoder_ = H264EncoderMf::create(width, height, options_.fps, options_.bitrateKbps, sink_);
            if (!encoder_) return false;
        }
        encodedWidth_ = width;
        encodedHeight_ = height;
        encodedFps_ = options_.fps;
        encodedBitrate_ = options_.bitrateKbps;
        keyframeRequested_.store(true);
        return true;
    }

    void stopEncoders() {
        if (hardware_) hardware_->stop();
        hardware_.reset();
        if (encoder_) encoder_->stop();
        encoder_.reset();
    }

    void noteHardwareFailure() {
        if (++hardwareFailures_ == kMaxHardwareFailures) log::warn(kTag, "这次采集不再尝试硬件编码，改用软件编码（CPU 占用较高）");
    }

    /**
     * 运行中的硬件编码器出了故障：重建（故障次数多了就是软件编码），当前画面立即重编为关键帧。
     * 显卡设备整个作废时（驱动更新、超时复位）不算编码器的错，重新打开采集。返回 false 表示软件编码器也建不起来。
     */
    bool recoverEncoder() {
        if (gorc::win::deviceRemoved(device_.Get())) {
            log::info(kTag, "显卡设备已复位，重新打开采集");
            duplication_.Reset();
            return true;
        }
        if (monotonicSeconds() - hardwareSince_ > kHardwareHealthySeconds) hardwareFailures_ = 0;
        noteHardwareFailure();
        const int prepared = prepareOutput(encodedWidth_, encodedHeight_);
        if (prepared == GORC_ERR_NOT_SUPPORTED) return false;
        if (prepared != GORC_OK) duplication_.Reset();  // 转换资源建不起来：走重开流程，整体重建
        publishState();  // 可能换成了软件编码
        dirty_ = hasImage_;
        return true;
    }

    /** 在采集线程上应用 configure 记下的参数；返回 false 表示编码器建不起来。 */
    bool applyPending() {
        std::optional<SenderOptions> next;
        std::optional<int64_t> display;
        {
            std::lock_guard<std::mutex> lock(pendingMutex_);
            next.swap(pending_);
            display.swap(pendingDisplay_);
        }
        if (!next && !display) return true;
        if (next) {
            options_.maxLongSide = next->maxLongSide;
            options_.fps = next->fps;
            options_.bitrateKbps = next->bitrateKbps;
            // 光标改由主控端本地绘制（或反过来）：当前画面按新设置重编一次，静止时也不会留着旧光标。
            if (next->showCursor != options_.showCursor) {
                options_.showCursor = next->showCursor;
                dirty_ = hasImage_;
            }
        }
        if (display && *display != targetDisplay_) {
            // 换显示器：按新显示器与当前参数整体重开（尺寸不同时重建编码器），下一帧为关键帧。
            targetDisplay_ = *display;
            const int reopened = openCapture();
            if (reopened == GORC_ERR_NOT_SUPPORTED) return false;
            if (reopened != GORC_OK) duplication_.Reset();  // 安全桌面等：走重开流程重试
            keyframeRequested_.store(true);
        } else if (next && duplication_) {
            // 复制失效、等待重开时什么也不用做：openCapture 会按新参数建全部资源。
            int width = 0;
            int height = 0;
            fitSize(sourceWidth_, sourceHeight_, options_.maxLongSide, width, height);
            const int prepared = prepareOutput(width, height);
            if (prepared == GORC_ERR_NOT_SUPPORTED) return false;
            if (prepared != GORC_OK) duplication_.Reset();  // 转换资源建不起来：走重开流程，整体重建
        }
        publishState();
        return true;
    }

    void publishState() {
        std::lock_guard<std::mutex> lock(stateMutex_);
        state_.sourceWidth = sourceWidth_;
        state_.sourceHeight = sourceHeight_;
        state_.refreshRate = refreshRate_;
        state_.width = encodedWidth_;
        state_.height = encodedHeight_;
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
        state_.encoder = hardware_ ? CodecInfo{CodecKind::Hardware, hardware_->name()} : CodecInfo{CodecKind::Software, "Media Foundation"};
    }

    void releaseCapture() {
        // 硬件编码器用的就是这个设备，要在设备之前停掉；软件编码器与设备无关，参数不变时留着接着用。
        if (hardware_) hardware_->stop();
        hardware_.reset();
        duplication_.Reset();
        releaseReadback();
        composed_.Reset();
        clean_.Reset();
        blitter_.reset();
        context_.Reset();
        device_.Reset();
    }

    void loop() {
        while (!stopped_.load()) {
            if (!applyPending()) break;
            if (!duplication_) {
                std::this_thread::sleep_for(kReopenDelay);
                if (stopped_.load()) break;
                const int reopened = openCapture();
                if (reopened != GORC_OK) {
                    // 编码器建不起来不会自己好；其余情况（安全桌面等）继续重试。
                    if (reopened == GORC_ERR_NOT_SUPPORTED) break;
                    duplication_.Reset();
                    continue;
                }
                log::info(kTag, "桌面复制已恢复");
            }
            const double interval = 1.0 / std::max(1, options_.fps);
            double now = monotonicSeconds();
            UINT timeout = kIdleTimeoutMillis;
            if (dirty_) {
                const double wait = lastEncode_ + interval - now;
                timeout = wait <= 0 ? 0 : std::min(kIdleTimeoutMillis, static_cast<UINT>(std::ceil(wait * 1000)));
            }
            DXGI_OUTDUPL_FRAME_INFO info{};
            ComPtr<IDXGIResource> resource;
            const HRESULT hr = duplication_->AcquireNextFrame(timeout, &info, &resource);
            if (SUCCEEDED(hr)) {
                if (info.LastPresentTime.QuadPart != 0 && resource) {
                    ComPtr<ID3D11Texture2D> desktop;
                    if (SUCCEEDED(resource.As(&desktop))) {
                        context_->CopyResource(clean_.Get(), desktop.Get());
                        hasImage_ = true;
                    }
                }
                resource.Reset();
                duplication_->ReleaseFrame();
                // 画面变了要重编；光标画进画面时，光标动了也要重编（光标由主控端本地绘制时不必）。
                const bool cursorMoved = options_.showCursor && info.LastMouseUpdateTime.QuadPart != 0;
                if (hasImage_ && (info.LastPresentTime.QuadPart != 0 || cursorMoved)) {
                    dirty_ = true;
                }
            } else if (hr != DXGI_ERROR_WAIT_TIMEOUT) {
                log::info(kTag, "桌面复制中断（" + gorc::win::hresultText(hr) + "），重新打开");
                duplication_.Reset();
                continue;
            }
            if (!hasImage_) continue;
            now = monotonicSeconds();
            const double idle = now - lastEncode_;
            if ((dirty_ && idle >= interval - 0.001) || (keyframeRequested_.load() && idle > kKeyframeResponse) ||
                idle >= kKeepaliveInterval) {
                const EncodeResult result = encodeCurrent(now);
                if (result == EncodeResult::Unavailable) break;
                if (result == EncodeResult::Done) {
                    dirty_ = false;
                    lastEncode_ = now;
                } else {
                    dirty_ = true;  // 没有交出去：回去取一次最新画面，马上再试
                }
            }
        }
    }

    enum class EncodeResult { Done, Retry, Unavailable };

    EncodeResult encodeCurrent(double now) {
        if (hardware_ && hardware_->failed()) return recoverEncoder() ? EncodeResult::Retry : EncodeResult::Unavailable;
        if (hardware_ && !hardware_->ready()) {
            // 还在编前一帧。等它收得下，但不拿手上这一帧去交：等的时候桌面可能又变了，回到循环里会先取最新的。
            hardware_->waitReady(1.0 / std::max(1, options_.fps));
            return EncodeResult::Retry;
        }
        context_->CopyResource(composed_.Get(), clean_.Get());
        if (options_.showCursor) drawCursor();
        if (gpuConvert_) {
            const RECT source{0, 0, sourceWidth_, sourceHeight_};
            const RECT dest{0, 0, encodedWidth_, encodedHeight_};
            ID3D11Texture2D *target = hardware_ ? hardware_->nextInput() : nv12_.Get();
            if (blitter_->blit(composed_.Get(), 0, source, target, dest) != gorc::win::BlitResult::Ok) {
                // 驱动不接受这组纹理（失败的步骤已由 VideoBlitter 记录）：改走 CPU，保证有画面；之后调整尺寸也不再试 GPU。
                log::warn(kTag, "显卡视频处理器无法转换桌面画面，改用 CPU 转换（CPU 占用较高）");
                gpuBlitFailed_ = true;
                releaseReadback();
                const int prepared = prepareOutput(encodedWidth_, encodedHeight_);
                if (prepared == GORC_ERR_NOT_SUPPORTED) return EncodeResult::Unavailable;
                if (prepared != GORC_OK) duplication_.Reset();
                publishState();
                return EncodeResult::Retry;
            }
        }
        const bool keyframe = keyframeRequested_.exchange(false);
        if (hardware_) {
            if (hardware_->encode(now, keyframe)) return EncodeResult::Done;
            if (keyframe) keyframeRequested_.store(true);
            return EncodeResult::Retry;
        }
        context_->CopyResource(readback_.Get(), gpuConvert_ ? nv12_.Get() : composed_.Get());
        D3D11_MAPPED_SUBRESOURCE mapped{};
        if (FAILED(context_->Map(readback_.Get(), 0, D3D11_MAP_READ, 0, &mapped))) return EncodeResult::Done;
        if (gpuConvert_) {
            const auto *luma = static_cast<const uint8_t *>(mapped.pData);
            // D3D11 的 NV12 映射：UV 平面紧跟在 Y 平面之后（RowPitch × 高度处）。
            const uint8_t *chroma = luma + static_cast<size_t>(mapped.RowPitch) * static_cast<size_t>(encodedHeight_);
            encoder_->encode(luma, mapped.RowPitch, chroma, mapped.RowPitch, now, keyframe);
        } else {
            const size_t lumaSize = static_cast<size_t>(encodedWidth_) * static_cast<size_t>(encodedHeight_);
            convertBgraToNv12(static_cast<const uint8_t *>(mapped.pData), mapped.RowPitch, sourceWidth_, sourceHeight_,
                              cpuFrame_.data(), cpuFrame_.data() + lumaSize, encodedWidth_, encodedHeight_);
            encoder_->encode(cpuFrame_.data(), static_cast<size_t>(encodedWidth_), cpuFrame_.data() + lumaSize,
                             static_cast<size_t>(encodedWidth_), now, keyframe);
        }
        context_->Unmap(readback_.Get(), 0);
        return EncodeResult::Done;
    }

    void drawCursor() {
        CURSORINFO cursor{};
        cursor.cbSize = sizeof(cursor);
        if (!GetCursorInfo(&cursor) || (cursor.flags & CURSOR_SHOWING) == 0 || cursor.hCursor == nullptr) return;
        if (cursor.hCursor != cachedCursor_) {
            ICONINFO icon{};
            if (GetIconInfo(cursor.hCursor, &icon)) {
                hotspot_ = POINT{static_cast<LONG>(icon.xHotspot), static_cast<LONG>(icon.yHotspot)};
                if (icon.hbmMask != nullptr) DeleteObject(icon.hbmMask);
                if (icon.hbmColor != nullptr) DeleteObject(icon.hbmColor);
            } else {
                hotspot_ = POINT{0, 0};
            }
            cachedCursor_ = cursor.hCursor;
        }
        const int x = cursor.ptScreenPos.x - outputOrigin_.x - hotspot_.x;
        const int y = cursor.ptScreenPos.y - outputOrigin_.y - hotspot_.y;
        // 光标不在这块屏幕上（多显示器）时不画。
        if (x >= sourceWidth_ || y >= sourceHeight_ || x < -64 || y < -64) return;
        ComPtr<IDXGISurface1> surface;
        HDC dc = nullptr;
        if (FAILED(composed_.As(&surface)) || FAILED(surface->GetDC(FALSE, &dc))) return;
        DrawIconEx(dc, x, y, cursor.hCursor, 0, 0, 0, nullptr, DI_NORMAL);
        surface->ReleaseDC(nullptr);
    }

    EncodedFrameSink sink_;
    std::thread thread_;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};

    // configure 记下的参数，由采集线程取走。
    std::mutex pendingMutex_;
    std::optional<SenderOptions> pending_;
    std::optional<int64_t> pendingDisplay_;
    std::mutex stateMutex_;
    SenderState state_;

    // 以下只在采集线程上访问（start 返回之前由启动方等待，不会并发）。
    SenderOptions options_;
    int64_t targetDisplay_ = 0;  // 要采集的显示器（\\.\DISPLAYn 的 n），0 为主显示器
    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;
    ComPtr<IDXGIOutputDuplication> duplication_;
    ComPtr<ID3D11Texture2D> clean_;     // 桌面复制的最新画面（不含光标）
    ComPtr<ID3D11Texture2D> composed_;  // 画上光标后送转换
    // 软件编码的输入（硬件编码时为空）。
    ComPtr<ID3D11Texture2D> nv12_;
    ComPtr<ID3D11Texture2D> readback_;
    std::unique_ptr<gorc::win::VideoBlitter> blitter_;
    // 两个编码器只有一个在用。
    std::unique_ptr<H264EncoderHw> hardware_;
    std::unique_ptr<H264EncoderMf> encoder_;
    LUID adapterLuid_{};
    int hardwareFailures_ = 0;
    double hardwareSince_ = 0;
    std::vector<uint8_t> cpuFrame_;
    POINT outputOrigin_{};
    POINT hotspot_{};
    HCURSOR cachedCursor_ = nullptr;
    int sourceWidth_ = 0;
    int sourceHeight_ = 0;
    int refreshRate_ = kDefaultRefreshRate;
    int encodedWidth_ = 0;
    int encodedHeight_ = 0;
    int encodedFps_ = 0;
    int encodedBitrate_ = 0;
    bool gpuConvert_ = false;
    bool gpuBlitFailed_ = false;  // 这块显卡转不了 NV12：不再尝试
    bool hasImage_ = false;
    bool dirty_ = false;
    double lastEncode_ = 0;
};

// ---- 合成测试画面 --------------------------------------------------------------------------------

class TestPatternSource final : public EncodedVideoSource {
public:
    TestPatternSource(const SenderOptions &options, EncodedFrameSink sink) : options_(options), sink_(std::move(sink)) {}
    ~TestPatternSource() override { stop(); }

    int start() {
        auto ready = std::make_shared<std::promise<int>>();
        std::future<int> result = ready->get_future();
        thread_ = std::thread([this, ready] { run(ready); });
        const int code = result.get();
        if (code != GORC_OK) stop();
        return code;
    }

    void requestKeyframe() override { keyframeRequested_.store(true); }

    void configure(const SenderOptions &options) override {
        std::lock_guard<std::mutex> lock(pendingMutex_);
        pending_ = options;
    }

    // 合成画面不随显示器变化；只检查显示器存在，会话层的切换流程（列表、选择、回报）在测试里照样走得通。
    int selectDisplay(int64_t displayId) override { return displayExists(displayId) ? GORC_OK : GORC_ERR_NOT_FOUND; }

    SenderState state() override {
        std::lock_guard<std::mutex> lock(stateMutex_);
        return state_;
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        if (!thread_.joinable()) return;
        if (thread_.get_id() == std::this_thread::get_id()) {
            thread_.detach();
        } else {
            thread_.join();
        }
    }

private:
    void run(const StartPromise &ready) {
        gorc::win::ComApartment apartment;
        const bool created = rebuild();
        ready->set_value(created ? GORC_OK : GORC_ERR_NOT_SUPPORTED);
        if (!created) return;
        log::info(kTag, "合成测试画面已开始（" + std::to_string(width_) + "×" + std::to_string(height_) + "）");
        auto next = std::chrono::steady_clock::now();
        uint64_t index = 0;
        while (!stopped_.load()) {
            if (!applyPending()) break;
            // 亮度是随帧移动的斜条纹：每帧都不同，编码器不会因为静止画面而省略内容。
            const size_t lumaSize = static_cast<size_t>(width_) * static_cast<size_t>(height_);
            for (int y = 0; y < height_; ++y) {
                uint8_t *row = frame_.data() + static_cast<size_t>(y) * static_cast<size_t>(width_);
                for (int x = 0; x < width_; ++x) {
                    row[x] = static_cast<uint8_t>(16 + ((x + y + static_cast<int>(index * 4)) / 8 % 2) * 200);
                }
            }
            encoder_->encode(frame_.data(), static_cast<size_t>(width_), frame_.data() + lumaSize,
                             static_cast<size_t>(width_), monotonicSeconds(), keyframeRequested_.exchange(false));
            ++index;
            const auto interval = std::chrono::duration<double>(1.0 / std::max(1, options_.fps));
            next += std::chrono::duration_cast<std::chrono::steady_clock::duration>(interval);
            std::this_thread::sleep_until(next);
        }
        if (encoder_) encoder_->stop();
        encoder_.reset();
    }

    /** 按当前参数建编码器与帧缓冲（色度固定为中性灰），并请求关键帧。 */
    bool rebuild() {
        fitSize(kTestPatternWidth, kTestPatternHeight, options_.maxLongSide, width_, height_);
        if (encoder_) encoder_->stop();
        encoder_ = H264EncoderMf::create(width_, height_, options_.fps, options_.bitrateKbps, sink_);
        frame_.assign(static_cast<size_t>(width_) * static_cast<size_t>(height_) * 3 / 2, 128);
        encodedFps_ = options_.fps;
        encodedBitrate_ = options_.bitrateKbps;
        keyframeRequested_.store(true);
        publishState();
        return encoder_ != nullptr;
    }

    bool applyPending() {
        std::optional<SenderOptions> next;
        {
            std::lock_guard<std::mutex> lock(pendingMutex_);
            next.swap(pending_);
        }
        if (!next) return true;
        options_.maxLongSide = next->maxLongSide;
        options_.fps = next->fps;
        options_.bitrateKbps = next->bitrateKbps;
        int width = 0;
        int height = 0;
        fitSize(kTestPatternWidth, kTestPatternHeight, options_.maxLongSide, width, height);
        if (width != width_ || height != height_ || options_.fps != encodedFps_) return rebuild();
        if (options_.bitrateKbps != encodedBitrate_) {
            if (!encoder_->setBitrate(options_.bitrateKbps)) return rebuild();
            encodedBitrate_ = options_.bitrateKbps;
        }
        publishState();
        return true;
    }

    void publishState() {
        std::lock_guard<std::mutex> lock(stateMutex_);
        state_.sourceWidth = kTestPatternWidth;
        state_.sourceHeight = kTestPatternHeight;
        state_.refreshRate = kDefaultRefreshRate;
        state_.width = width_;
        state_.height = height_;
        state_.fps = options_.fps;
        state_.bitrateKbps = options_.bitrateKbps;
        state_.encoder = CodecInfo{CodecKind::Software, "Media Foundation"};
    }

    SenderOptions options_;  // 只在采集线程上访问
    EncodedFrameSink sink_;
    std::thread thread_;
    std::unique_ptr<H264EncoderMf> encoder_;
    std::vector<uint8_t> frame_;
    int width_ = 0;
    int height_ = 0;
    int encodedFps_ = 0;
    int encodedBitrate_ = 0;
    std::atomic<bool> keyframeRequested_{true};
    std::atomic<bool> stopped_{false};
    std::mutex pendingMutex_;
    std::optional<SenderOptions> pending_;
    std::mutex stateMutex_;
    SenderState state_;
};

}  // namespace gorc::video::windows

namespace gorc::video {

int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out) {
    if (!gorc::win::mediaFoundationReady()) return GORC_ERR_NOT_SUPPORTED;
    if (options.source == GORC_VIDEO_SOURCE_TEST_PATTERN) {
        auto source = std::make_unique<windows::TestPatternSource>(options, std::move(sink));
        const int result = source->start();
        if (result != GORC_OK) return result;
        out = std::move(source);
        return GORC_OK;
    }
    if (options.source != GORC_VIDEO_SOURCE_SCREEN) return GORC_ERR_NOT_SUPPORTED;  // 噪点画面只在 macOS 实现
    auto source = std::make_unique<windows::ScreenSource>(options, std::move(sink));
    const int result = source->start();
    if (result != GORC_OK) return result;
    out = std::move(source);
    return GORC_OK;
}

// Windows 采集屏幕不需要系统授权。
int screenCapturePermission(bool) { return 1; }

}  // namespace gorc::video
