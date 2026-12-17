// Windows 视频接收（docs/04 §6、§8）：组好的 Annex-B 帧 → Media Foundation 解码（NV12）→ D3D11 视频处理器
// → JAWT 取得的 Canvas HWND 上的交换链（flip 模型）。
//
// - 解码与呈现在引擎自己的线程上（docs/02 §4.3 的接收/解码线程），网络线程只入队，不被解码耗时拖住。
// - 不设抖动缓冲：解码完立即呈现，Present 不等垂直同步（窗口模式下由 DWM 合成，不会撕裂）。
// - 从关键帧起播：等待关键帧期间与解码失败时丢帧并请求关键帧（PLI，间隔 ≥ 300 ms），不显示花屏。
// - 渲染目标可以随时更换或清空：Canvas removeNotify 之前 Kotlin 会清空，这里在调用线程上同步释放旧交换链，
//   之后不再碰那个 HWND。没有渲染目标时只解码（诊断与测试），不创建 D3D 设备。
// - 窗口缩放而画面静止时，100 ms 内按新尺寸重画最后一帧。
#include "platform/windows/win_common.hpp"

#include <d3d11.h>
#include <dxgi1_2.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <future>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"
#include "platform/windows/d3d11_video.hpp"
#include "platform/windows/h264_decoder_mf.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video::windows {
namespace {

using gorc::win::ComPtr;
using gorc::win::H264DecoderMf;

constexpr const char *kTag = "video";
constexpr double kKeyframeRequestInterval = 0.3;
/** 没有新帧时也定期醒来：检查窗口尺寸，必要时重画最后一帧。 */
constexpr auto kIdleWake = std::chrono::milliseconds(100);
/** 接收队列上限：解码长时间跟不上时清空，从下一个关键帧继续，不让延迟无限累积。 */
constexpr size_t kMaxQueuedFrames = 60;

/** 等比缩放并居中（与主控端输入坐标的换算方式一致：RemoteInputForwarder）。 */
RECT aspectFit(LONG contentWidth, LONG contentHeight, UINT targetWidth, UINT targetHeight) {
    const auto fullWidth = static_cast<LONG>(targetWidth);
    const auto fullHeight = static_cast<LONG>(targetHeight);
    if (contentWidth <= 0 || contentHeight <= 0) return RECT{0, 0, fullWidth, fullHeight};
    const double scale = std::min(static_cast<double>(fullWidth) / contentWidth, static_cast<double>(fullHeight) / contentHeight);
    const auto width = static_cast<LONG>(std::lround(contentWidth * scale));
    const auto height = static_cast<LONG>(std::lround(contentHeight * scale));
    const LONG left = (fullWidth - width) / 2;
    const LONG top = (fullHeight - height) / 2;
    return RECT{left, top, left + width, top + height};
}

}  // namespace

class WindowsVideoRenderer final : public VideoRenderer {
public:
    WindowsVideoRenderer(std::function<void()> requestKeyframe, std::shared_ptr<ReceiverCounters> counters, HWND target)
        : requestKeyframe_(std::move(requestKeyframe)), counters_(std::move(counters)), target_(target) {}

    ~WindowsVideoRenderer() override { stop(); }

    int start() {
        auto ready = std::make_shared<std::promise<int>>();
        std::future<int> result = ready->get_future();
        thread_ = std::thread([this, ready] { run(ready); });
        // 解码器创建只需几十毫秒，同步等待结果，失败时调用方能拿到明确的错误码。
        const int code = result.get();
        if (code != GORC_OK) stop();
        return code;
    }

    void submit(std::vector<std::byte> &&frame) override {
        if (stopped_.load()) return;
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            if (queue_.size() >= kMaxQueuedFrames) {
                queue_.clear();
                overflowed_ = true;
            }
            queue_.push_back(std::move(frame));
        }
        queueSignal_.notify_one();
    }

    void setRenderTarget(void *target) override {
        if (stopped_.load()) return;
        {
            std::lock_guard<std::mutex> lock(presentMutex_);
            const auto window = static_cast<HWND>(target);
            if (window == target_) return;
            releaseSwapChain();
            target_ = window;
        }
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            presentRequested_ = true;
        }
        queueSignal_.notify_one();
    }

    void stop() override {
        if (stopped_.exchange(true)) return;
        queueSignal_.notify_all();
        if (!thread_.joinable()) return;
        // 极端情况下最后一个引用在解码线程里释放（关键帧回调持有的会话随之析构）：不能自己等自己。
        if (thread_.get_id() == std::this_thread::get_id()) {
            thread_.detach();
        } else {
            thread_.join();
        }
    }

private:
    void run(const std::shared_ptr<std::promise<int>> &ready) {
        gorc::win::ComApartment apartment;
        decoder_ = H264DecoderMf::create();
        ready->set_value(decoder_ ? GORC_OK : GORC_ERR_NOT_SUPPORTED);
        if (!decoder_) return;
        std::deque<std::vector<std::byte>> batch;
        for (;;) {
            bool presentRequested = false;
            bool overflowed = false;
            {
                std::unique_lock<std::mutex> lock(queueMutex_);
                queueSignal_.wait_for(lock, kIdleWake,
                                      [this] { return stopped_.load() || !queue_.empty() || presentRequested_; });
                if (stopped_.load()) break;
                batch.swap(queue_);
                presentRequested = presentRequested_;
                presentRequested_ = false;
                overflowed = overflowed_;
                overflowed_ = false;
            }
            if (overflowed) {
                log::warn(kTag, "解码积压过多，清空队列并等待关键帧");
                waitingForKeyframe_ = true;
                decoder_->reset();
                drop();
            }
            // 积压时每帧都要解码（P 帧依赖前一帧），呈现只看最新的。
            for (const auto &frame : batch) {
                if (stopped_.load()) break;
                decodeFrame(frame);
            }
            batch.clear();
            std::lock_guard<std::mutex> lock(presentMutex_);
            if (presentRequested || windowResized()) present();
        }
        decoder_.reset();
        std::lock_guard<std::mutex> lock(presentMutex_);
        releaseDevice();
    }

    void requestKeyframeThrottled() {
        const double now = gorc::win::monotonicSeconds();
        if (now - lastKeyframeRequest_ < kKeyframeRequestInterval) return;
        lastKeyframeRequest_ = now;
        requestKeyframe_();
    }

    // 不持有 presentMutex_ 时调用：关键帧请求会进入会话层的锁，而会话层可能正持锁调用 setRenderTarget。
    void drop() {
        counters_->framesDropped.fetch_add(1, std::memory_order_relaxed);
        requestKeyframeThrottled();
    }

    void decodeFrame(const std::vector<std::byte> &frame) {
        const auto *data = reinterpret_cast<const uint8_t *>(frame.data());
        bool hasIdr = false;
        bool hasSlice = false;
        for (const NalUnit &nal : splitAnnexB(data, frame.size())) {
            if (nal.type() == kNalIdr) hasIdr = true;
            if (nal.type() == kNalSlice || nal.type() == kNalIdr) hasSlice = true;
        }
        if (!hasSlice) return drop();
        if (waitingForKeyframe_ && !hasIdr) return drop();
        const bool decoded =
            decoder_->decode(data, frame.size(), [this](const H264DecoderMf::Frame &output) { onDecoded(output); });
        if (!decoded) {
            if (!waitingForKeyframe_) log::warn(kTag, "解码失败，等待关键帧");
            waitingForKeyframe_ = true;
            decoder_->reset();
            return drop();
        }
        if (hasIdr) waitingForKeyframe_ = false;
    }

    void onDecoded(const H264DecoderMf::Frame &frame) {
        counters_->framesDecoded.fetch_add(1, std::memory_order_relaxed);
        counters_->width.store(frame.visibleWidth);
        counters_->height.store(frame.visibleHeight);
        std::lock_guard<std::mutex> lock(presentMutex_);
        if (target_ == nullptr || !ensureDevice()) return;
        upload(frame);
        present();
    }

    // ---- 以下在 presentMutex_ 下调用 ----

    bool ensureDevice() {
        if (device_) return true;
        if (deviceFailed_) return false;
        const HRESULT hr = gorc::win::createVideoDevice(nullptr, device_, context_);
        if (FAILED(hr)) {
            deviceFailed_ = true;
            log::warn(kTag, "创建 D3D11 设备失败（" + gorc::win::hresultText(hr) + "），只解码不显示");
            return false;
        }
        blitter_ = std::make_unique<gorc::win::VideoBlitter>(device_.Get(), context_.Get());
        return true;
    }

    bool createFrameTextures(int width, int height) {
        frameTexture_.Reset();
        uploadTexture_.Reset();
        hasFrame_ = false;
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(width);
        desc.Height = static_cast<UINT>(height);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        // 视频处理器的输入纹理：不同驱动接受的绑定标志不同，依次尝试。
        HRESULT hr = E_FAIL;
        for (const UINT bind : {static_cast<UINT>(D3D11_BIND_SHADER_RESOURCE), static_cast<UINT>(D3D11_BIND_DECODER), 0u}) {
            desc.BindFlags = bind;
            hr = device_->CreateTexture2D(&desc, nullptr, &frameTexture_);
            if (SUCCEEDED(hr)) break;
        }
        if (SUCCEEDED(hr)) {
            desc.Usage = D3D11_USAGE_STAGING;
            desc.BindFlags = 0;
            desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
            hr = device_->CreateTexture2D(&desc, nullptr, &uploadTexture_);
        }
        if (FAILED(hr)) {
            log::warn(kTag, "创建画面纹理失败（" + gorc::win::hresultText(hr) + "）");
            frameTexture_.Reset();
            uploadTexture_.Reset();
            return false;
        }
        textureWidth_ = width;
        textureHeight_ = height;
        return true;
    }

    void upload(const H264DecoderMf::Frame &frame) {
        if ((!frameTexture_ || textureWidth_ != frame.bufferWidth || textureHeight_ != frame.bufferHeight) &&
            !createFrameTextures(frame.bufferWidth, frame.bufferHeight)) {
            return;
        }
        D3D11_MAPPED_SUBRESOURCE mapped{};
        if (FAILED(context_->Map(uploadTexture_.Get(), 0, D3D11_MAP_WRITE, 0, &mapped))) return;
        auto *luma = static_cast<uint8_t *>(mapped.pData);
        const auto width = static_cast<size_t>(frame.bufferWidth);
        const auto height = static_cast<size_t>(frame.bufferHeight);
        const size_t rowPitch = mapped.RowPitch;
        // D3D11 的 NV12 映射：UV 平面紧跟在 Y 平面之后（RowPitch × 高度处），行跨度相同。
        for (size_t row = 0; row < height; ++row) std::memcpy(luma + row * rowPitch, frame.data + row * frame.pitch, width);
        uint8_t *chroma = luma + rowPitch * height;
        const uint8_t *sourceChroma = frame.data + frame.pitch * height;
        for (size_t row = 0; row < height / 2; ++row) {
            std::memcpy(chroma + row * rowPitch, sourceChroma + row * frame.pitch, width);
        }
        context_->Unmap(uploadTexture_.Get(), 0);
        context_->CopyResource(frameTexture_.Get(), uploadTexture_.Get());
        visible_ = RECT{frame.visibleLeft, frame.visibleTop, frame.visibleLeft + frame.visibleWidth,
                        frame.visibleTop + frame.visibleHeight};
        hasFrame_ = true;
    }

    bool clientSize(UINT &width, UINT &height) const {
        RECT client{};
        if (target_ == nullptr || !GetClientRect(target_, &client)) return false;
        width = static_cast<UINT>(std::max<LONG>(1, client.right - client.left));
        height = static_cast<UINT>(std::max<LONG>(1, client.bottom - client.top));
        return true;
    }

    bool windowResized() const {
        if (target_ == nullptr || !hasFrame_) return false;
        if (!swapChain_) return true;
        UINT width = 0;
        UINT height = 0;
        return clientSize(width, height) && (width != swapWidth_ || height != swapHeight_);
    }

    bool createSwapChain(UINT width, UINT height) {
        ComPtr<IDXGIDevice> dxgiDevice;
        ComPtr<IDXGIAdapter> adapter;
        ComPtr<IDXGIFactory2> factory;
        HRESULT hr = device_.As(&dxgiDevice);
        if (SUCCEEDED(hr)) hr = dxgiDevice->GetAdapter(&adapter);
        if (SUCCEEDED(hr)) hr = adapter->GetParent(IID_PPV_ARGS(&factory));
        if (SUCCEEDED(hr)) {
            DXGI_SWAP_CHAIN_DESC1 desc{};
            desc.Width = width;
            desc.Height = height;
            desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
            desc.SampleDesc.Count = 1;
            desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
            desc.BufferCount = 2;
            desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
            desc.Scaling = DXGI_SCALING_STRETCH;
            desc.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
            hr = factory->CreateSwapChainForHwnd(device_.Get(), target_, &desc, nullptr, nullptr, &swapChain_);
            if (FAILED(hr)) {
                // flip 模型不可用时（旧系统、个别驱动）退回传统的 bitblt 模型。
                desc.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;
                desc.BufferCount = 1;
                hr = factory->CreateSwapChainForHwnd(device_.Get(), target_, &desc, nullptr, nullptr, &swapChain_);
            }
        }
        if (FAILED(hr)) {
            if (!loggedSwapChainFailure_) {
                loggedSwapChainFailure_ = true;
                log::warn(kTag, "创建交换链失败（" + gorc::win::hresultText(hr) + "）");
            }
            swapChain_.Reset();
            return false;
        }
        // 窗口归 AWT 管：不让 DXGI 接管 Alt+Enter 全屏切换等窗口行为。
        factory->MakeWindowAssociation(target_, DXGI_MWA_NO_WINDOW_CHANGES | DXGI_MWA_NO_ALT_ENTER);
        swapWidth_ = width;
        swapHeight_ = height;
        log::info(kTag, "画面交换链已创建（" + std::to_string(width) + "×" + std::to_string(height) + "）");
        return true;
    }

    void releaseSwapChain() {
        if (!swapChain_) return;
        swapChain_.Reset();
        swapWidth_ = 0;
        swapHeight_ = 0;
        if (context_) {
            context_->ClearState();
            context_->Flush();
        }
    }

    void releaseDevice() {
        releaseSwapChain();
        frameTexture_.Reset();
        uploadTexture_.Reset();
        blitter_.reset();
        context_.Reset();
        device_.Reset();
        hasFrame_ = false;
    }

    void present() {
        if (target_ == nullptr || !hasFrame_ || !device_ || !blitter_) return;
        UINT width = 0;
        UINT height = 0;
        if (!clientSize(width, height)) return;
        if (!swapChain_ && !createSwapChain(width, height)) return;
        if (width != swapWidth_ || height != swapHeight_) {
            const HRESULT hr = swapChain_->ResizeBuffers(0, width, height, DXGI_FORMAT_UNKNOWN, 0);
            if (FAILED(hr)) {
                log::warn(kTag, "调整交换链尺寸失败（" + gorc::win::hresultText(hr) + "），重建");
                releaseSwapChain();
                return;
            }
            swapWidth_ = width;
            swapHeight_ = height;
        }
        if (!blitter_->configure(static_cast<UINT>(textureWidth_), static_cast<UINT>(textureHeight_), DXGI_FORMAT_NV12,
                                 width, height, DXGI_FORMAT_B8G8R8A8_UNORM)) {
            return;
        }
        ComPtr<ID3D11Texture2D> backBuffer;
        if (FAILED(swapChain_->GetBuffer(0, IID_PPV_ARGS(&backBuffer)))) return;
        const RECT dest = aspectFit(visible_.right - visible_.left, visible_.bottom - visible_.top, width, height);
        const bool drawn = blitter_->blit(frameTexture_.Get(), 0, visible_, backBuffer.Get(), dest);
        backBuffer.Reset();
        if (!drawn) return;
        const HRESULT hr = swapChain_->Present(0, 0);
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET) {
            // 显卡驱动更新、TDR 等：丢掉整套设备，下一帧重建。
            log::warn(kTag, "显卡设备丢失（" + gorc::win::hresultText(hr) + "），下一帧重建");
            releaseDevice();
            return;
        }
        if (!loggedFirstPresent_) {
            loggedFirstPresent_ = true;
            log::info(kTag, "首帧已呈现到窗口");
        }
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::thread thread_;
    std::atomic<bool> stopped_{false};

    // 接收队列（网络线程写，解码线程读）。
    std::mutex queueMutex_;
    std::condition_variable queueSignal_;
    std::deque<std::vector<std::byte>> queue_;
    bool presentRequested_ = false;
    bool overflowed_ = false;

    // 呈现状态：解码线程与 setRenderTarget 的调用线程共用，持 presentMutex_ 访问。
    std::mutex presentMutex_;
    HWND target_ = nullptr;
    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;
    std::unique_ptr<gorc::win::VideoBlitter> blitter_;
    ComPtr<IDXGISwapChain1> swapChain_;
    UINT swapWidth_ = 0;
    UINT swapHeight_ = 0;
    ComPtr<ID3D11Texture2D> frameTexture_;
    ComPtr<ID3D11Texture2D> uploadTexture_;
    int textureWidth_ = 0;
    int textureHeight_ = 0;
    RECT visible_{};
    bool hasFrame_ = false;
    bool deviceFailed_ = false;
    bool loggedSwapChainFailure_ = false;
    bool loggedFirstPresent_ = false;

    // 只在解码线程上访问。
    std::unique_ptr<H264DecoderMf> decoder_;
    bool waitingForKeyframe_ = true;
    double lastKeyframeRequest_ = 0;
};

}  // namespace gorc::video::windows

namespace gorc::video {

int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe,
                       std::shared_ptr<ReceiverCounters> counters, std::unique_ptr<VideoRenderer> &out) {
    if (!gorc::win::mediaFoundationReady()) return GORC_ERR_NOT_SUPPORTED;
    auto renderer = std::make_unique<windows::WindowsVideoRenderer>(std::move(requestKeyframe), std::move(counters),
                                                                    static_cast<HWND>(renderTarget));
    const int result = renderer->start();
    if (result != GORC_OK) return result;
    out = std::move(renderer);
    return GORC_OK;
}

}  // namespace gorc::video
