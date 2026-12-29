// Windows 视频接收（docs/04 §6、§8）：组好的 Annex-B 帧 → Media Foundation 解码（NV12）→ D3D11 视频处理器
// → JAWT 取得的 Canvas HWND 上的交换链（flip 模型）。
//
// - 优先用显卡解码：解码与呈现共用一个 D3D11 设备，画面从解码到上屏一直在显存里。显卡不支持、解码反复出错、解出的纹理画不上去时
//   改用软件解码并请求关键帧；显卡设备作废（驱动更新、超时复位）时换新设备接着用显卡，反复作废才放弃。
// - 解码与呈现在引擎自己的线程上（docs/02 §4.3 的接收/解码线程），网络线程只入队，不被解码耗时拖住。
// - 不设抖动缓冲：解码完立即呈现，Present 不等垂直同步（窗口模式下由 DWM 合成，不会撕裂）。
// - 从关键帧起播：等待关键帧期间与解码失败时丢帧并请求关键帧（PLI，间隔 ≥ 300 ms），不显示花屏。
// - 渲染目标可以随时更换或清空：Canvas removeNotify 之前 Kotlin 会清空，这里在调用线程上同步释放旧交换链，
//   之后不再碰那个 HWND。没有渲染目标时只解码（诊断与测试），不呈现。
// - 窗口缩放而画面静止时，100 ms 内按新尺寸重画最后一帧。
// - 显卡视频处理器对纹理的要求因驱动而异：输出视图建不起来就经中间纹理，输入视图建不起来就换纹理绑定方式，
//   都不行退回 CPU 缩放与颜色转换，保证有画面（失败的步骤记日志，便于后续针对性优化）。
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
#include <iterator>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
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
/**
 * GPU 路径画面纹理的绑定标志候选：视频处理器输入视图对绑定标志的要求因驱动而异（实测有驱动拒绝只带
 * SHADER_RESOURCE 的纹理），解码器输出纹理用的 DECODER 最通用，排在最前。
 */
constexpr UINT kFrameBindFlags[] = {D3D11_BIND_DECODER, D3D11_BIND_SHADER_RESOURCE, D3D11_BIND_RENDER_TARGET, 0};
/** 一帧里 GPU 路径最多尝试几次（换输出方式、换纹理绑定方式）。 */
constexpr int kMaxGpuAttempts = 6;
/**
 * 这段时间里硬件解码出错这么多次就改用软件。偶尔一次多半是码流的问题，等关键帧就好；软件也解不了的码流，改用软件并不吃亏。
 */
constexpr int kMaxHardwareErrors = 3;
constexpr double kHardwareErrorWindow = 10.0;
/** 送进去这么多帧都没有画面出来：低延迟模式下本该一帧进一帧出，说明硬件解码器卡住了。 */
constexpr int kMaxSilentInputs = 10;
/** 显卡设备作废这么多次之后不再用它解码。 */
constexpr int kMaxDeviceLosses = 3;

uint8_t clampByte(int value) { return static_cast<uint8_t>(std::clamp(value, 0, 255)); }

/**
 * CPU 兜底的 NV12（BT.709 limited）→ BGRA：把 visible 区域就近采样缩放到 canvas 的 dest 区域，
 * canvas 其余部分由调用方预先清零（黑边）。frame 为紧凑排列，行跨度等于 frameWidth。
 */
void convertNv12ToBgra(const uint8_t *frame, int frameWidth, int frameHeight, const RECT &visible, uint8_t *canvas,
                       UINT canvasWidth, const RECT &dest) {
    const LONG destWidth = dest.right - dest.left;
    const LONG destHeight = dest.bottom - dest.top;
    const LONG visibleWidth = visible.right - visible.left;
    const LONG visibleHeight = visible.bottom - visible.top;
    if (destWidth <= 0 || destHeight <= 0 || visibleWidth <= 0 || visibleHeight <= 0) return;
    const auto pitch = static_cast<size_t>(frameWidth);
    const uint8_t *chroma = frame + pitch * static_cast<size_t>(frameHeight);
    std::vector<size_t> columns(static_cast<size_t>(destWidth));
    for (LONG x = 0; x < destWidth; ++x) {
        columns[static_cast<size_t>(x)] = static_cast<size_t>(visible.left + x * visibleWidth / destWidth);
    }
    for (LONG y = 0; y < destHeight; ++y) {
        const auto sourceY = static_cast<size_t>(visible.top + y * visibleHeight / destHeight);
        const uint8_t *lumaRow = frame + sourceY * pitch;
        const uint8_t *chromaRow = chroma + (sourceY / 2) * pitch;
        uint8_t *out = canvas + (static_cast<size_t>(dest.top + y) * canvasWidth + static_cast<size_t>(dest.left)) * 4;
        for (const size_t sourceX : columns) {
            const size_t pair = sourceX & ~static_cast<size_t>(1);
            const int c = lumaRow[sourceX] - 16;
            const int d = chromaRow[pair] - 128;
            const int e = chromaRow[pair + 1] - 128;
            out[0] = clampByte((298 * c + 541 * d + 128) / 256);
            out[1] = clampByte((298 * c - 55 * d - 136 * e + 128) / 256);
            out[2] = clampByte((298 * c + 459 * e + 128) / 256);
            out[3] = 255;
            out += 4;
        }
    }
}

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

    void submit(std::vector<std::byte> &&frame, int64_t captureMicros) override {
        if (stopped_.load()) return;
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            if (queue_.size() >= kMaxQueuedFrames) {
                queue_.clear();
                overflowed_ = true;
            }
            queue_.push_back(QueuedFrame{std::move(frame), captureMicros});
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
        createDecoder();
        ready->set_value(decoder_ ? GORC_OK : GORC_ERR_NOT_SUPPORTED);
        if (!decoder_) return;
        std::deque<QueuedFrame> batch;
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
                if (decoder_) decoder_->reset();
                drop();
            }
            // 积压时每帧都要解码（P 帧依赖前一帧），呈现只看最新的。
            for (const auto &queued : batch) {
                if (stopped_.load()) break;
                decodeFrame(queued.data, queued.captureMicros);
            }
            batch.clear();
            {
                std::lock_guard<std::mutex> lock(presentMutex_);
                if (presentRequested || windowResized()) present();
            }
            handlePresentFailure();
        }
        decoder_.reset();
        std::lock_guard<std::mutex> lock(presentMutex_);
        releaseDevice();
    }

    /** 能用显卡就用显卡，否则软件解码；都不行时 decoder_ 为空。不持有 presentMutex_ 时调用。 */
    void createDecoder() {
        decoder_.reset();
        silentInputs_ = 0;
        hardwareErrors_ = 0;
        if (hardwareAllowed_) {
            ComPtr<ID3D11Device> device;
            {
                std::lock_guard<std::mutex> lock(presentMutex_);
                if (ensureDevice()) device = device_;
            }
            if (device) decoder_ = H264DecoderMf::create(device.Get());
            if (!decoder_) hardwareAllowed_ = false;
        }
        if (!decoder_) decoder_ = H264DecoderMf::create(nullptr);
        counters_->setDecoder(!decoder_                ? CodecInfo{}
                              : decoder_->hardware() ? CodecInfo{CodecKind::Hardware, decoder_->adapter()}
                                                     : CodecInfo{CodecKind::Software, "Media Foundation"});
    }

    /**
     * 换掉出了问题的硬件解码器，从下一个关键帧重新开始。显卡设备作废时换新设备接着用显卡，否则改用软件。
     * 不能在解码回调里调用（会销毁正在用的解码器），也不能持有 presentMutex_。
     */
    void replaceDecoder(const char *reason) {
        bool deviceLost = false;
        {
            std::lock_guard<std::mutex> lock(presentMutex_);
            deviceLost = !device_ || gorc::win::deviceRemoved(device_.Get());
            if (deviceLost) releaseDevice();
            loggedFirstPresent_ = false;
            presentFailed_ = false;
        }
        if (!deviceLost || ++deviceLosses_ >= kMaxDeviceLosses) hardwareAllowed_ = false;
        log::warn(kTag, std::string("硬件解码中断（") + reason + "），" + (hardwareAllowed_ ? "换新的显卡设备重新开始" : "改用软件解码"));
        createDecoder();
        waitingForKeyframe_ = true;
        requestKeyframeThrottled();
    }

    /** present 发现显卡解出的画面画不上去，或设备作废了。它在解码回调里被调用，不能当场换解码器，记下来到这里处理。 */
    void handlePresentFailure() {
        bool failed = false;
        {
            std::lock_guard<std::mutex> lock(presentMutex_);
            std::swap(failed, presentFailed_);
        }
        if (failed && decoder_ && decoder_->hardware()) replaceDecoder("画面无法呈现");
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

    void decodeFrame(const std::vector<std::byte> &frame, int64_t captureMicros) {
        const auto *data = reinterpret_cast<const uint8_t *>(frame.data());
        bool hasIdr = false;
        bool hasSlice = false;
        for (const NalUnit &nal : splitAnnexB(data, frame.size())) {
            if (nal.type() == kNalIdr) hasIdr = true;
            if (nal.type() == kNalSlice || nal.type() == kNalIdr) hasSlice = true;
        }
        if (!hasSlice || !decoder_) return drop();
        if (waitingForKeyframe_ && !hasIdr) return drop();
        ++silentInputs_;
        const bool decoded = decoder_->decode(data, frame.size(), captureMicros,
                                              [this](const H264DecoderMf::Frame &output) { onDecoded(output); });
        const bool stuck = decoder_->hardware() && silentInputs_ >= kMaxSilentInputs;
        if (!decoded || stuck) {
            if (!waitingForKeyframe_) log::warn(kTag, "解码失败，等待关键帧");
            waitingForKeyframe_ = true;
            if (stuck) {
                replaceDecoder("一直没有画面输出");
            } else if (decoder_->hardware() && tooManyHardwareErrors()) {
                replaceDecoder("连续解码失败");
            } else {
                decoder_->reset();
                silentInputs_ = 0;
            }
            return drop();
        }
        if (hasIdr) waitingForKeyframe_ = false;
        handlePresentFailure();
    }

    /** 记一次硬件解码失败；设备作废时不必等到次数用完。 */
    bool tooManyHardwareErrors() {
        const double now = gorc::win::monotonicSeconds();
        if (now - lastHardwareError_ > kHardwareErrorWindow) hardwareErrors_ = 0;
        lastHardwareError_ = now;
        if (++hardwareErrors_ >= kMaxHardwareErrors) return true;
        std::lock_guard<std::mutex> lock(presentMutex_);
        return !device_ || gorc::win::deviceRemoved(device_.Get());
    }

    void onDecoded(const H264DecoderMf::Frame &frame) {
        counters_->framesDecoded.fetch_add(1, std::memory_order_relaxed);
        counters_->width.store(frame.visibleWidth);
        counters_->height.store(frame.visibleHeight);
        silentInputs_ = 0;
        {
            std::lock_guard<std::mutex> lock(presentMutex_);
            // 软件解码要把整帧复制一份才留得住，没有渲染目标时省掉；显存里的画面只是多持有一会儿，之后有了目标能立即画出来。
            if (frame.texture != nullptr) {
                holdFrame(frame);
                present();
            } else if (target_ != nullptr) {
                storeFrame(frame);
                present();
            }
        }
        // 已交给交换链（Present 返回）：此刻即“呈现”时刻（docs/04 §11）。
        counters_->latency.record(frame.tag);
    }

    // ---- 以下在 presentMutex_ 下调用 ----

    /** 留住显存里的最近一帧，窗口缩放时重画用。换上新的一帧时旧的随之还给解码器。 */
    void holdFrame(const H264DecoderMf::Frame &frame) {
        heldSample_ = frame.sample;
        heldTexture_ = frame.texture;
        heldSlice_ = frame.arraySlice;
        visible_ = RECT{frame.visibleLeft, frame.visibleTop, frame.visibleLeft + frame.visibleWidth,
                        frame.visibleTop + frame.visibleHeight};
        hasFrame_ = true;
    }

    void dropHeldFrame() {
        if (!heldTexture_) return;
        heldTexture_.Reset();
        heldSample_.Reset();
        hasFrame_ = false;
    }

    /** 留一份紧凑排列的 NV12：GPU 路径换纹理重传、CPU 路径转换、窗口缩放时重画都从这里取。 */
    void storeFrame(const H264DecoderMf::Frame &frame) {
        dropHeldFrame();
        const auto width = static_cast<size_t>(frame.bufferWidth);
        const auto height = static_cast<size_t>(frame.bufferHeight);
        lastFrame_.resize(width * height * 3 / 2);
        for (size_t row = 0; row < height; ++row) {
            std::memcpy(lastFrame_.data() + row * width, frame.data + row * frame.pitch, width);
        }
        const uint8_t *sourceChroma = frame.data + frame.pitch * height;
        uint8_t *chroma = lastFrame_.data() + width * height;
        for (size_t row = 0; row < height / 2; ++row) {
            std::memcpy(chroma + row * width, sourceChroma + row * frame.pitch, width);
        }
        frameWidth_ = frame.bufferWidth;
        frameHeight_ = frame.bufferHeight;
        visible_ = RECT{frame.visibleLeft, frame.visibleTop, frame.visibleLeft + frame.visibleWidth,
                        frame.visibleTop + frame.visibleHeight};
        hasFrame_ = true;
        frameUploaded_ = false;
    }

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

    /** GPU 路径的 NV12 画面纹理：视频处理器对输入纹理绑定标志的要求因驱动而异，从 bindIndex_ 起依次尝试。 */
    bool createFrameTexture() {
        frameTexture_.Reset();
        uploadTexture_.Reset();
        frameUploaded_ = false;
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(frameWidth_);
        desc.Height = static_cast<UINT>(frameHeight_);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        HRESULT hr = E_FAIL;
        for (; bindIndex_ < std::size(kFrameBindFlags); ++bindIndex_) {
            desc.BindFlags = kFrameBindFlags[bindIndex_];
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
        textureWidth_ = frameWidth_;
        textureHeight_ = frameHeight_;
        return true;
    }

    bool uploadFrame() {
        D3D11_MAPPED_SUBRESOURCE mapped{};
        if (FAILED(context_->Map(uploadTexture_.Get(), 0, D3D11_MAP_WRITE, 0, &mapped))) return false;
        auto *luma = static_cast<uint8_t *>(mapped.pData);
        const auto width = static_cast<size_t>(frameWidth_);
        const auto height = static_cast<size_t>(frameHeight_);
        const size_t rowPitch = mapped.RowPitch;
        // D3D11 的 NV12 映射：UV 平面紧跟在 Y 平面之后（RowPitch × 高度处），行跨度相同。
        for (size_t row = 0; row < height; ++row) {
            std::memcpy(luma + row * rowPitch, lastFrame_.data() + row * width, width);
        }
        uint8_t *chroma = luma + rowPitch * height;
        const uint8_t *sourceChroma = lastFrame_.data() + width * height;
        for (size_t row = 0; row < height / 2; ++row) {
            std::memcpy(chroma + row * rowPitch, sourceChroma + row * width, width);
        }
        context_->Unmap(uploadTexture_.Get(), 0);
        context_->CopyResource(frameTexture_.Get(), uploadTexture_.Get());
        frameUploaded_ = true;
        return true;
    }

    ID3D11Texture2D *ensureIntermediate(UINT width, UINT height) {
        if (intermediate_ && intermediateWidth_ == width && intermediateHeight_ == height) return intermediate_.Get();
        intermediate_.Reset();
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = width;
        desc.Height = height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_RENDER_TARGET;
        if (FAILED(device_->CreateTexture2D(&desc, nullptr, &intermediate_))) {
            intermediate_.Reset();
            return nullptr;
        }
        intermediateWidth_ = width;
        intermediateHeight_ = height;
        return intermediate_.Get();
    }

    /**
     * GPU 路径：视频处理器把画面缩放、转色后画进交换链缓冲。按失败的步骤调整——输出视图建不起来就经中间纹理再复制，
     * 输入视图建不起来就换一种纹理绑定方式；都不行返回 false，由调用方退回 CPU 路径。
     */
    bool presentGpu(ID3D11Texture2D *backBuffer, UINT width, UINT height, const RECT &dest) {
        if (!blitter_->configure(static_cast<UINT>(frameWidth_), static_cast<UINT>(frameHeight_), DXGI_FORMAT_NV12,
                                 width, height, DXGI_FORMAT_B8G8R8A8_UNORM)) {
            return false;
        }
        for (int attempt = 0; attempt < kMaxGpuAttempts; ++attempt) {
            if ((!frameTexture_ || textureWidth_ != frameWidth_ || textureHeight_ != frameHeight_) &&
                !createFrameTexture()) {
                return false;
            }
            if (!frameUploaded_ && !uploadFrame()) return false;
            ID3D11Texture2D *output = useIntermediate_ ? ensureIntermediate(width, height) : backBuffer;
            if (output == nullptr) return false;
            const gorc::win::BlitResult result = blitter_->blit(frameTexture_.Get(), 0, visible_, output, dest);
            if (result == gorc::win::BlitResult::Ok) {
                if (useIntermediate_) context_->CopyResource(backBuffer, output);
                return true;
            }
            if (result == gorc::win::BlitResult::OutputViewFailed && !useIntermediate_) {
                useIntermediate_ = true;
                log::info(kTag, "交换链缓冲不能直接作视频处理器输出，改经中间纹理");
                continue;
            }
            if (result == gorc::win::BlitResult::InputViewFailed && bindIndex_ + 1 < std::size(kFrameBindFlags)) {
                ++bindIndex_;
                log::info(kTag, "换一种画面纹理绑定方式重试（第 " + std::to_string(bindIndex_ + 1) + " 种）");
                frameTexture_.Reset();
                continue;
            }
            return false;
        }
        return false;
    }

    /** 显存里的画面直接由视频处理器画进交换链缓冲；画不了时返回 false，由解码线程改用软件解码，那条路径的兜底更多。 */
    bool presentHeld(ID3D11Texture2D *backBuffer, UINT width, UINT height, const RECT &dest) {
        D3D11_TEXTURE2D_DESC desc{};
        heldTexture_->GetDesc(&desc);
        if (!blitter_->configure(desc.Width, desc.Height, DXGI_FORMAT_NV12, width, height, DXGI_FORMAT_B8G8R8A8_UNORM)) {
            return false;
        }
        for (;;) {
            ID3D11Texture2D *output = useIntermediate_ ? ensureIntermediate(width, height) : backBuffer;
            if (output == nullptr) return false;
            const gorc::win::BlitResult result = blitter_->blit(heldTexture_.Get(), heldSlice_, visible_, output, dest);
            if (result == gorc::win::BlitResult::Ok) {
                if (useIntermediate_) context_->CopyResource(backBuffer, output);
                return true;
            }
            if (result != gorc::win::BlitResult::OutputViewFailed || useIntermediate_) return false;
            useIntermediate_ = true;
            log::info(kTag, "交换链缓冲不能直接作视频处理器输出，改经中间纹理");
        }
    }

    /** CPU 兜底：在 CPU 上缩放并转成 BGRA，直接写进交换链缓冲。画质与性能都不如 GPU 路径，但不挑显卡驱动。 */
    void presentCpu(ID3D11Texture2D *backBuffer, UINT width, UINT height, const RECT &dest) {
        canvas_.assign(static_cast<size_t>(width) * static_cast<size_t>(height) * 4, 0);
        convertNv12ToBgra(lastFrame_.data(), frameWidth_, frameHeight_, visible_, canvas_.data(), width, dest);
        context_->UpdateSubresource(backBuffer, 0, nullptr, canvas_.data(), width * 4, 0);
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
            // 可能在界面线程上（setRenderTarget），同时解码线程正用同一个上下文解码：设备开了多线程保护，两边的调用逐个进行，
            // ClearState 只清三维管线的绑定，不影响解码。
            context_->ClearState();
            context_->Flush();
        }
    }

    /** 丢掉整套显卡对象（设备丢失、渲染器停止）；最近一帧若有 CPU 副本就保留，设备重建后可以立即重画。 */
    void releaseDevice() {
        releaseSwapChain();
        dropHeldFrame();
        frameTexture_.Reset();
        uploadTexture_.Reset();
        intermediate_.Reset();
        blitter_.reset();
        context_.Reset();
        device_.Reset();
        frameUploaded_ = false;
    }

    void present() {
        if (target_ == nullptr || !hasFrame_ || !ensureDevice()) return;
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
        ComPtr<ID3D11Texture2D> backBuffer;
        if (FAILED(swapChain_->GetBuffer(0, IID_PPV_ARGS(&backBuffer)))) return;
        const RECT dest = aspectFit(visible_.right - visible_.left, visible_.bottom - visible_.top, width, height);
        if (heldTexture_) {
            if (!presentHeld(backBuffer.Get(), width, height, dest)) {
                presentFailed_ = true;
                return;
            }
        } else if (!cpuPath_ && !presentGpu(backBuffer.Get(), width, height, dest)) {
            cpuPath_ = true;
            frameTexture_.Reset();
            uploadTexture_.Reset();
            intermediate_.Reset();
            log::warn(kTag, "显卡视频处理器无法呈现画面，改用 CPU 缩放与颜色转换（CPU 占用较高）");
        }
        if (cpuPath_ && !heldTexture_) presentCpu(backBuffer.Get(), width, height, dest);
        backBuffer.Reset();
        const HRESULT hr = swapChain_->Present(0, 0);
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET) {
            // 显卡驱动更新、TDR 等：丢掉整套设备，下一帧重建。
            // 硬件解码器用的也是它，由解码线程一并换掉（handlePresentFailure）。
            log::warn(kTag, "显卡设备丢失（" + gorc::win::hresultText(hr) + "），下一帧重建");
            releaseDevice();
            presentFailed_ = true;
            return;
        }
        if (!loggedFirstPresent_) {
            loggedFirstPresent_ = true;
            log::info(kTag, std::string("首帧已呈现到窗口（") + (heldTexture_ ? "硬件解码，" : "软件解码，") +
                                (cpuPath_ && !heldTexture_ ? "CPU 转换" : useIntermediate_ ? "GPU 转换，经中间纹理" : "GPU 转换") + "）");
        }
    }

    std::function<void()> requestKeyframe_;
    std::shared_ptr<ReceiverCounters> counters_;
    std::thread thread_;
    std::atomic<bool> stopped_{false};

    // 接收队列（网络线程写，解码线程读）。
    std::mutex queueMutex_;
    std::condition_variable queueSignal_;
    struct QueuedFrame {
        std::vector<std::byte> data;
        int64_t captureMicros;
    };
    std::deque<QueuedFrame> queue_;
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
    std::vector<uint8_t> lastFrame_;  // 最近一帧 NV12，紧凑排列（行跨度 = 缓冲宽度）
    int frameWidth_ = 0;
    int frameHeight_ = 0;
    RECT visible_{};
    bool hasFrame_ = false;
    // 硬件解码的最近一帧：解码器纹理数组里的一张。sample 不放，解码器就不会覆盖它。
    ComPtr<IMFSample> heldSample_;
    ComPtr<ID3D11Texture2D> heldTexture_;
    UINT heldSlice_ = 0;
    bool presentFailed_ = false;
    bool frameUploaded_ = false;
    ComPtr<ID3D11Texture2D> frameTexture_;   // GPU 路径：视频处理器的输入
    ComPtr<ID3D11Texture2D> uploadTexture_;  // GPU 路径：上传用的暂存纹理
    ComPtr<ID3D11Texture2D> intermediate_;   // GPU 路径：交换链缓冲不能直接作输出时的中间纹理
    UINT intermediateWidth_ = 0;
    UINT intermediateHeight_ = 0;
    int textureWidth_ = 0;
    int textureHeight_ = 0;
    size_t bindIndex_ = 0;
    bool useIntermediate_ = false;
    bool cpuPath_ = false;
    std::vector<uint8_t> canvas_;  // CPU 路径：窗口大小的 BGRA
    bool deviceFailed_ = false;
    bool loggedSwapChainFailure_ = false;
    bool loggedFirstPresent_ = false;

    // 只在解码线程上访问。
    std::unique_ptr<H264DecoderMf> decoder_;
    bool hardwareAllowed_ = !gorc::win::softwareCodecForced();
    int silentInputs_ = 0;  // 送进解码器后还没有画面出来的帧数
    int hardwareErrors_ = 0;
    double lastHardwareError_ = 0;
    int deviceLosses_ = 0;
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
