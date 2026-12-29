#include "platform/windows/h264_encoder_hw.hpp"

#include "platform/windows/h264_mf_common.hpp"

#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <strmif.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <deque>
#include <iterator>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "platform/windows/d3d11_video.hpp"
#include "util/log.hpp"

namespace gorc::win {
namespace {

constexpr const char *kTag = "video";
/**
 * 编码器里最多同时有几帧。一帧太少：4K 一帧要编十来毫秒，高刷新率下得让前后两帧在编码器里首尾相接；
 * 再多就是排队，只会增加延迟。
 */
constexpr size_t kMaxInFlight = 2;
/**
 * 输入纹理轮流使用。提交之后编码器还会继续读那张纹理，不能马上画下一帧；比同时在编的多两张，
 * 轮到同一张时它那一帧早已输出，输出之后驱动还没完全放手的那一小会儿也让得开。
 */
constexpr size_t kInputTextures = kMaxInFlight + 2;
/** 编码器这么久没有输出、或不再收画面就当作坏了。要比静止画面的保活间隔（1 秒）长，否则个别不出帧的编码器会被误判。 */
constexpr double kStallSeconds = 2.0;
/** 连续这么多次报错就当作坏了；偶尔一次（桌面切换、码率刚改）多半会自己恢复。 */
constexpr int kMaxErrors = 3;
/** 自检：第一帧要等驱动建好编码会话，之后每帧都该很快。 */
constexpr double kFirstFrameSeconds = 1.5;
constexpr double kTestFrameSeconds = 0.4;
/** 驱动的一次调用最多占用这么久；再久就是卡死了。 */
constexpr auto kCallTimeout = std::chrono::milliseconds(1000);
constexpr double kDrainSeconds = 0.5;
constexpr double kExitSeconds = 2.0;
/**
 * 关键帧间隔取一个很大的数，等于只按需要出。不能随便写大：有的编码器用 16 位保存它，超过 65535 会被截断成小得多的值，
 * 或者整项不生效、退回默认的一两秒一个关键帧。
 */
constexpr ULONG kMaxGop = 60000;
constexpr UINT kIntelVendor = 0x8086;

struct Candidate {
    ComPtr<IMFActivate> activate;
    std::string name;
};

std::string stringAttribute(IMFActivate *activate, const GUID &key) {
    LPWSTR text = nullptr;
    UINT32 length = 0;
    if (FAILED(activate->GetAllocatedString(key, &text, &length)) || text == nullptr) return {};
    std::string result = toUtf8(text);
    CoTaskMemFree(text);
    return result;
}

/** 接管 MFTEnum* 返回的数组（元素与数组都由调用方释放）。vendor 不为空时只留这家的。 */
void collect(IMFActivate **activates, UINT32 count, const std::string &vendor, std::vector<Candidate> &out) {
    for (UINT32 i = 0; i < count; ++i) {
        Candidate candidate;
        candidate.activate.Attach(activates[i]);
        if (!candidate.activate) continue;
        if (!vendor.empty() && stringAttribute(candidate.activate.Get(), MFT_ENUM_HARDWARE_VENDOR_ID_Attribute) != vendor) continue;
        candidate.name = stringAttribute(candidate.activate.Get(), MFT_FRIENDLY_NAME_Attribute);
        if (candidate.name.empty()) candidate.name = "未命名编码器";
        out.push_back(std::move(candidate));
    }
    CoTaskMemFree(activates);
}

/**
 * 找采集所用的那块显卡上的硬件编码器。电脑里常有两块显卡（核显加独显、服务器上的计算卡），默认枚举会把别的显卡的编码器
 * 排在前面，而我们的纹理在采集用的显卡上：交给别的显卡要么失败，要么每帧跨卡复制、越积越慢。
 */
std::vector<Candidate> findEncoders(const AdapterInfo &adapter) {
    const MFT_REGISTER_TYPE_INFO input{MFMediaType_Video, MFVideoFormat_NV12};
    const MFT_REGISTER_TYPE_INFO output{MFMediaType_Video, MFVideoFormat_H264};
    constexpr UINT32 kFlags = MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER;
    std::vector<Candidate> found;
    ComPtr<IMFAttributes> attributes;
    HRESULT hr = MFCreateAttributes(&attributes, 1);
    if (SUCCEEDED(hr)) {
        hr = attributes->SetBlob(MFT_ENUM_ADAPTER_LUID, reinterpret_cast<const UINT8 *>(&adapter.luid),
                                 static_cast<UINT32>(sizeof(adapter.luid)));
    }
    IMFActivate **activates = nullptr;
    UINT32 count = 0;
    if (SUCCEEDED(hr)) {
        hr = MFTEnum2(MFT_CATEGORY_VIDEO_ENCODER, kFlags, &input, &output, attributes.Get(), &activates, &count);
    }
    if (SUCCEEDED(hr)) collect(activates, count, {}, found);
    if (!found.empty()) return found;

    // 个别驱动没有登记自己属于哪块显卡，按显卡找不到。改为列出全部，再用厂商号排除明显属于别的显卡的。
    char vendor[16];
    std::snprintf(vendor, sizeof(vendor), "VEN_%04X", adapter.vendorId);
    activates = nullptr;
    count = 0;
    hr = MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, kFlags, &input, &output, &activates, &count);
    if (SUCCEEDED(hr)) collect(activates, count, vendor, found);
    return found;
}

/**
 * 已经通过自检的“显卡 + 编码器 + 尺寸”。调整画质会频繁重建编码器，每次都自检会多卡几十毫秒；
 * 运行中出过故障的会从这里去掉，下次重新自检。
 */
class VerifiedEncoders {
public:
    bool contains(const std::string &key) {
        std::lock_guard<std::mutex> lock(mutex_);
        return keys_.count(key) != 0;
    }
    void add(const std::string &key) {
        std::lock_guard<std::mutex> lock(mutex_);
        keys_.insert(key);
    }
    void remove(const std::string &key) {
        std::lock_guard<std::mutex> lock(mutex_);
        keys_.erase(key);
    }

private:
    std::mutex mutex_;
    std::set<std::string> keys_;
};

VerifiedEncoders &verifiedEncoders() {
    static VerifiedEncoders instance;
    return instance;
}

std::string sizeText(int width, int height) { return std::to_string(width) + "×" + std::to_string(height); }

}  // namespace

/**
 * 一次编码会话。采集线程与事件线程共同持有：驱动卡死、事件线程退不出来时，采集线程可以放手离开，
 * 事件线程用到的对象仍然有效。
 */
class H264EncoderHw::Session {
public:
    Session(int width, int height, int fps, int bitrateKbps)
        : width_(width), height_(height), fps_(std::max(1, fps)), bitrateKbps_(bitrateKbps) {}

    /** 激活并配置编码器，开始接收事件。失败时 reason 说明原因，调用方仍要 close。 */
    static bool open(const std::shared_ptr<Session> &self, const Candidate &candidate, ID3D11Device *device,
                     const AdapterInfo &adapter, std::string &reason) {
        if (!self->configure(candidate, device, adapter, reason)) return false;
        self->thread_ = std::thread([held = self]() mutable {
            ComApartment apartment;
            // 移进函数体：线程结束时先放掉编码器对象，再退出 COM 套间。
            const std::shared_ptr<Session> session = std::move(held);
            session->eventLoop();
        });
        return true;
    }

    /**
     * 自检：一帧进、一帧出，而且能按要求出关键帧。有的编码器会攒一两帧才输出（延迟凭空多出几十毫秒），
     * 有的不理会关键帧请求（对方丢包后再也恢复不了画面），有的干脆不输出，都不能用。
     */
    bool selfTest(std::string &reason) {
        constexpr int kFrames = 3;
        for (int i = 0; i < kFrames; ++i) {
            const double limit = i == 0 ? kFirstFrameSeconds : kTestFrameSeconds;
            const double deadline = monotonicSeconds() + limit;
            waitReady(limit);
            if (failed()) {
                reason = failureText();
                return false;
            }
            const bool forced = i == kFrames - 1;
            nextInput();
            if (!ready() || !encode(monotonicSeconds(), forced)) {
                reason = "自检第 " + std::to_string(i + 1) + " 帧交不进去";
                return false;
            }
            bool keyframe = false;
            if (!waitOutputs(static_cast<uint64_t>(i) + 1, std::max(0.0, deadline - monotonicSeconds()), keyframe)) {
                reason = failed() ? failureText() : "自检第 " + std::to_string(i + 1) + " 帧在 " + std::to_string(static_cast<int>(limit * 1000)) +
                         " ms 内没有输出";
                return false;
            }
            if ((i == 0 || forced) && !keyframe) {
                reason = i == 0 ? "第一帧不是关键帧" : "不按要求出关键帧";
                return false;
            }
        }
        return true;
    }

    /** 从这里开始把编出的帧交给 sink；自检的帧不会交出去。 */
    void attach(video::EncodedFrameSink sink, std::string verifiedKey) {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            verifiedKey_ = std::move(verifiedKey);
        }
        std::lock_guard<std::mutex> lock(sinkMutex_);
        sink_ = std::move(sink);
    }

    bool ready() {
        std::lock_guard<std::mutex> lock(mutex_);
        return readyLocked();
    }

    void waitReady(double timeoutSeconds) {
        std::unique_lock<std::mutex> lock(mutex_);
        changed_.wait_for(lock, std::chrono::duration<double>(timeoutSeconds),
                          [this] { return readyLocked() || !failure_.empty(); });
    }

    bool failed() {
        std::string reason;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (!failure_.empty()) return true;
            const double now = monotonicSeconds();
            if (!pending_.empty() && now - pending_.front().submittedAt > kStallSeconds) {
                reason = "提交的画面一直没有编出来";
            } else if (credits_ <= 0 && pending_.empty() && now - lastActivity_ > kStallSeconds) {
                reason = "编码器不再接收画面";
            } else {
                return false;
            }
        }
        fail(reason);
        return true;
    }

    const std::string &name() const { return name_; }

    std::string failureText() {
        std::lock_guard<std::mutex> lock(mutex_);
        return failure_;
    }

    ID3D11Texture2D *nextInput() { return inputs_[nextInput_].Get(); }

    bool encode(double timestampSeconds, bool forceKeyframe) {
        if (!ready()) return false;
        ComPtr<IMFMediaBuffer> buffer;
        HRESULT hr = MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), inputs_[nextInput_].Get(), 0, FALSE, &buffer);
        if (SUCCEEDED(hr)) {
            // 新建的纹理缓冲长度为 0，有的编码器会当成空帧。
            ComPtr<IMF2DBuffer> buffer2d;
            DWORD length = 0;
            if (SUCCEEDED(buffer.As(&buffer2d)) && SUCCEEDED(buffer2d->GetContiguousLength(&length))) {
                buffer->SetCurrentLength(length);
            }
        }
        // 编码器按样本时间算码率、对应输出，必须递增。
        const auto wanted = static_cast<LONGLONG>(timestampSeconds * static_cast<double>(kMfTicksPerSecond));
        const LONGLONG time = std::max(wanted, lastTime_ + 1);
        ComPtr<IMFSample> sample;
        if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
        if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer.Get());
        if (SUCCEEDED(hr)) hr = sample->SetSampleTime(time);
        if (SUCCEEDED(hr)) hr = sample->SetSampleDuration(kMfTicksPerSecond / fps_);
        if (FAILED(hr)) {
            noteError("准备编码输入", hr);
            return false;
        }
        std::unique_lock<std::timed_mutex> call(callMutex_, kCallTimeout);
        if (!call.owns_lock()) {
            fail("显卡驱动没有响应");
            return false;
        }
        {
            // 先登记再提交：输出事件可能在 ProcessInput 返回之前就到了。
            std::lock_guard<std::mutex> lock(mutex_);
            --credits_;
            lastActivity_ = monotonicSeconds();
            pending_.push_back(Pending{time, timestampSeconds, lastActivity_});
        }
        if (forceKeyframe) setCodecUInt(codec_.Get(), CODECAPI_AVEncVideoForceKeyFrame, 1, "ForceKeyFrame");
        hr = transform_->ProcessInput(0, sample.Get(), 0);
        call.unlock();
        if (FAILED(hr)) {
            {
                std::lock_guard<std::mutex> lock(mutex_);
                if (!pending_.empty() && pending_.back().time == time) pending_.pop_back();
                // “现在收不下”说明这次的许可本来就不作数；其他错误没有消耗它，还给下一帧。
                if (hr != MF_E_NOTACCEPTING) ++credits_;
            }
            noteError("提交编码", hr);
            return false;
        }
        lastTime_ = time;
        nextInput_ = (nextInput_ + 1) % inputs_.size();
        return true;
    }

    bool setBitrate(int bitrateKbps) {
        std::unique_lock<std::timed_mutex> call(callMutex_, kCallTimeout);
        if (!call.owns_lock()) return false;
        if (!setCodecUInt(codec_.Get(), CODECAPI_AVEncCommonMeanBitRate, static_cast<ULONG>(bitrateKbps) * 1000, "MeanBitRate")) {
            log::info(kTag, "硬件编码器不支持编码中改码率，按新码率重建");
            return false;
        }
        bitrateKbps_ = bitrateKbps;
        return true;
    }

    /**
     * 按 Media Foundation 要求的顺序收尾：先让编码器把手上的帧编完，再结束、关闭，等事件线程离开之后才释放。
     * 手上还有工作时就释放，NVIDIA 的编码器会在它自己的线程里崩溃，连带整个进程。
     */
    void close() {
        if (closed_) return;
        closed_ = true;
        {
            std::lock_guard<std::mutex> lock(sinkMutex_);
            sink_ = nullptr;
        }
        const double started = monotonicSeconds();
        bool finished = !thread_.joinable() || waitThread(0);
        if (transform_ && !finished) {
            bool draining = false;
            {
                std::unique_lock<std::timed_mutex> call(callMutex_, kCallTimeout);
                if (!call.owns_lock()) return abandon();
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    draining_ = true;
                }
                transform_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
                draining = SUCCEEDED(transform_->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0));
            }
            if (draining) finished = waitThread(kDrainSeconds);
        }
        if (transform_) {
            {
                std::unique_lock<std::timed_mutex> call(callMutex_, kCallTimeout);
                if (!call.owns_lock()) return abandon();
                if (streaming_) transform_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            }
            shutdownTransform();
        }
        if (!finished) finished = waitThread(kExitSeconds);
        if (activate_) activate_->ShutdownObject();
        if (thread_.joinable()) {
            if (!finished) return abandon();
            thread_.join();
        }
        const double elapsed = monotonicSeconds() - started;
        if (elapsed > 0.2) log::info(kTag, "硬件编码器关闭用了 " + std::to_string(static_cast<int>(elapsed * 1000)) + " ms");
    }

private:
    struct Pending {
        LONGLONG time;            // 交给编码器的样本时间
        double timestampSeconds;  // 对应的采集时刻，原样交给 sink，不受编码器改写时间的影响
        double submittedAt;
    };

    bool configure(const Candidate &candidate, ID3D11Device *device, const AdapterInfo &adapter, std::string &reason) {
        name_ = candidate.name;
        activate_ = candidate.activate;
        const auto failedAt = [&reason](const char *step, HRESULT hr) {
            reason = std::string(step) + "失败（" + hresultText(hr) + "）";
            return false;
        };
        HRESULT hr = activate_->ActivateObject(IID_PPV_ARGS(&transform_));
        if (FAILED(hr)) return failedAt("激活", hr);
        ComPtr<IMFAttributes> attributes;
        hr = transform_->GetAttributes(&attributes);
        if (FAILED(hr)) return failedAt("读取属性", hr);
        UINT32 async = FALSE;
        if (FAILED(attributes->GetUINT32(MF_TRANSFORM_ASYNC, &async)) || async == FALSE) {
            reason = "不是异步编码器";
            return false;
        }
        // 异步 MFT 默认锁着，应用声明自己会按事件驱动之后才能用。
        hr = attributes->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE);
        if (FAILED(hr)) return failedAt("解锁异步模式", hr);
        attributes->SetUINT32(CODECAPI_AVLowLatencyMode, TRUE);
        hr = createDeviceManager(device, manager_);
        if (SUCCEEDED(hr)) {
            hr = transform_->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(manager_.Get()));
        }
        if (FAILED(hr)) return failedAt("使用采集的显卡设备", hr);
        hr = transform_.As(&codec_);
        if (FAILED(hr)) return failedAt("取编码参数接口", hr);
        applySettings(adapter);

        const auto bitsPerSecond = static_cast<UINT32>(bitrateKbps_) * 1000;
        ComPtr<IMFMediaType> outputType;
        hr = createVideoType(MFVideoFormat_H264, width_, height_, fps_, outputType);
        if (SUCCEEDED(hr)) hr = outputType->SetUINT32(MF_MT_AVG_BITRATE, bitsPerSecond);
        if (SUCCEEDED(hr)) hr = outputType->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High);
        if (SUCCEEDED(hr)) hr = outputType->SetUINT32(MF_MT_MAX_KEYFRAME_SPACING, gopSize());
        if (SUCCEEDED(hr)) hr = transform_->SetOutputType(0, outputType.Get(), 0);
        if (FAILED(hr)) return failedAt("设置 H.264 输出格式", hr);
        ComPtr<IMFMediaType> inputType;
        hr = createVideoType(MFVideoFormat_NV12, width_, height_, fps_, inputType);
        if (SUCCEEDED(hr)) hr = transform_->SetInputType(0, inputType.Get(), 0);
        if (FAILED(hr)) return failedAt("设置 NV12 输入格式", hr);
        // 有的编码器在协商格式时把参数改回默认值，再设一遍。
        applySettings(adapter);

        MFT_OUTPUT_STREAM_INFO info{};
        hr = transform_->GetOutputStreamInfo(0, &info);
        if (FAILED(hr)) return failedAt("读取输出信息", hr);
        if ((info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) == 0) {
            reason = "编码器不自己分配输出缓冲";
            return false;
        }
        hr = transform_.As(&events_);
        if (FAILED(hr)) return failedAt("取编码事件接口", hr);
        hr = createInputs(device);
        if (FAILED(hr)) return failedAt("创建输入纹理", hr);
        seedParameterSets();

        lastActivity_ = monotonicSeconds();
        hr = transform_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        if (SUCCEEDED(hr)) hr = transform_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        if (FAILED(hr)) return failedAt("开始编码", hr);
        streaming_ = true;
        return true;
    }

    ULONG gopSize() const { return std::min(static_cast<ULONG>(fps_) * 3600, kMaxGop); }

    void applySettings(const AdapterInfo &adapter) {
        ICodecAPI *codec = codec_.Get();
        setCodecBool(codec, CODECAPI_AVLowLatencyMode, true, "LowLatencyMode");
        setCodecUInt(codec, CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR, "CBR");
        setCodecUInt(codec, CODECAPI_AVEncCommonMeanBitRate, static_cast<ULONG>(bitrateKbps_) * 1000, "MeanBitRate");
        // B 帧至少增加一帧延迟（docs/04 §5）。
        setCodecUInt(codec, CODECAPI_AVEncMPVDefaultBPictureCount, 0, "BPictureCount");
        setCodecUInt(codec, CODECAPI_AVEncMPVGOPSize, gopSize(), "GOPSize");
        // 较早的 Intel 核显按默认的“均衡”编一帧 2K 要 20 ms 左右，跟不上 60 帧；像素量比 1080p60 大不少时改用最快的预设，
        // 1080p60 以内保留默认，画质更好。
        constexpr double kBalancedPixelRate = 1920.0 * 1080.0 * 60.0 * 1.2;
        const double pixelRate = static_cast<double>(width_) * height_ * fps_;
        if (adapter.vendorId == kIntelVendor && pixelRate > kBalancedPixelRate) {
            setCodecUInt(codec, CODECAPI_AVEncCommonQualityVsSpeed, 0, "QualityVsSpeed");
        }
    }

    HRESULT createInputs(ID3D11Device *device) {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(width_);
        desc.Height = static_cast<UINT>(height_);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        // 视频处理器往里画要 RENDER_TARGET；VIDEO_ENCODER 让驱动可以直接读而不再复制一份，不是每个驱动都接受这个组合。
        const UINT candidates[] = {D3D11_BIND_RENDER_TARGET | D3D11_BIND_VIDEO_ENCODER, D3D11_BIND_RENDER_TARGET};
        HRESULT hr = E_FAIL;
        for (const UINT flags : candidates) {
            desc.BindFlags = flags;
            inputs_.clear();
            hr = S_OK;
            for (size_t i = 0; i < kInputTextures && SUCCEEDED(hr); ++i) {
                ComPtr<ID3D11Texture2D> texture;
                hr = device->CreateTexture2D(&desc, nullptr, &texture);
                if (SUCCEEDED(hr)) inputs_.push_back(std::move(texture));
            }
            if (SUCCEEDED(hr)) return hr;
        }
        return hr;
    }

    void seedParameterSets() {
        ComPtr<IMFMediaType> type;
        if (SUCCEEDED(transform_->GetOutputCurrentType(0, &type))) builder_.seed(type.Get());
    }

    /** 关闭编码器：还在等事件的 GetEvent 会返回 MF_E_SHUTDOWN，事件线程随之退出。 */
    void shutdownTransform() {
        ComPtr<IMFShutdown> shutdown;
        if (SUCCEEDED(transform_.As(&shutdown))) shutdown->Shutdown();
    }

    // ---- 事件线程 ----

    void eventLoop() {
        for (;;) {
            if (isAbandoned()) {
                // 采集线程没等到驱动返回就走了，剩下的在这里收尾，不让编码会话一直占着显卡。
                transform_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
                shutdownTransform();
                activate_->ShutdownObject();
                break;
            }
            // 一直等到有事件为止；close 关闭编码器后返回 MF_E_SHUTDOWN。
            ComPtr<IMFMediaEvent> event;
            const HRESULT hr = events_->GetEvent(0, &event);
            if (FAILED(hr)) {
                if (hr != MF_E_SHUTDOWN) fail("等待编码事件失败（" + hresultText(hr) + "）");
                break;
            }
            MediaEventType type = MEUnknown;
            HRESULT status = S_OK;
            event->GetType(&type);
            event->GetStatus(&status);
            if (type == METransformDrainComplete) break;
            if (type == MEError || FAILED(status)) {
                fail("编码器报告故障（" + hresultText(status) + "）");
                break;
            }
            if (type == METransformNeedInput) {
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    lastActivity_ = monotonicSeconds();
                    if (!draining_) ++credits_;
                }
                changed_.notify_all();
            } else if (type == METransformHaveOutput) {
                pullOutput();
            }
        }
        {
            std::lock_guard<std::mutex> lock(mutex_);
            threadDone_ = true;
        }
        changed_.notify_all();
    }

    void pullOutput() {
        MFT_OUTPUT_DATA_BUFFER output{};
        DWORD status = 0;
        HRESULT hr = S_OK;
        {
            std::lock_guard<std::timed_mutex> call(callMutex_);
            hr = transform_->ProcessOutput(0, 1, &output, &status);
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                // 接受新格式之后编码器会再发一次“有输出”。
                ComPtr<IMFMediaType> type;
                hr = transform_->GetOutputAvailableType(0, 0, &type);
                if (SUCCEEDED(hr)) hr = transform_->SetOutputType(0, type.Get(), 0);
                if (SUCCEEDED(hr)) seedParameterSets();
            }
        }
        ComPtr<IMFSample> sample;
        sample.Attach(output.pSample);
        if (output.pEvents != nullptr) output.pEvents->Release();
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
        if (FAILED(hr)) {
            // 收尾时编码器可能已经关了一半，报错不算故障。
            if (!isDraining()) noteError("取编码输出", hr);
            return;
        }
        if (!sample) return;
        std::vector<std::byte> frame;
        bool keyframe = false;
        const bool usable = builder_.build(sample.Get(), frame, keyframe);
        LONGLONG time = 0;
        sample->GetSampleTime(&time);
        double timestampSeconds = static_cast<double>(time) / static_cast<double>(kMfTicksPerSecond);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            lastActivity_ = monotonicSeconds();
            takePending(time, timestampSeconds);
            if (usable) {
                ++outputs_;
                lastKeyframe_ = keyframe;
                errors_ = 0;
            }
        }
        changed_.notify_all();
        if (!usable) {
            if (!isDraining()) noteError("整理编码输出", E_UNEXPECTED);
            return;
        }
        std::lock_guard<std::mutex> lock(sinkMutex_);
        if (sink_) sink_(std::move(frame), timestampSeconds, keyframe);
    }

    /** 找到这份输出是哪一帧。没有 B 帧，先进先出；时间更早却没有输出的是编码器跳过的帧。 */
    void takePending(LONGLONG time, double &timestampSeconds) {
        while (pending_.size() > 1 && pending_.front().time < time && pending_[1].time <= time) pending_.pop_front();
        if (pending_.empty()) return;
        timestampSeconds = pending_.front().timestampSeconds;
        pending_.pop_front();
    }

    // ---- 状态 ----

    bool readyLocked() const { return failure_.empty() && !draining_ && credits_ > 0 && pending_.size() < kMaxInFlight; }

    bool isDraining() {
        std::lock_guard<std::mutex> lock(mutex_);
        return draining_;
    }

    bool isAbandoned() {
        std::lock_guard<std::mutex> lock(mutex_);
        return abandoned_;
    }

    bool waitOutputs(uint64_t count, double timeoutSeconds, bool &keyframe) {
        std::unique_lock<std::mutex> lock(mutex_);
        const bool arrived = changed_.wait_for(lock, std::chrono::duration<double>(timeoutSeconds),
                                               [&] { return outputs_ >= count || !failure_.empty(); });
        keyframe = lastKeyframe_;
        return arrived && outputs_ >= count;
    }

    bool waitThread(double timeoutSeconds) {
        std::unique_lock<std::mutex> lock(mutex_);
        return changed_.wait_for(lock, std::chrono::duration<double>(timeoutSeconds), [this] { return threadDone_; });
    }

    void noteError(const char *step, HRESULT hr) {
        int errors = 0;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            errors = ++errors_;
        }
        const std::string reason = std::string(step) + "失败（" + hresultText(hr) + "）";
        if (errors >= kMaxErrors) {
            fail(reason);
        } else {
            log::info(kTag, "硬件编码器" + reason);
        }
    }

    void fail(const std::string &reason) {
        std::string key;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (!failure_.empty() || draining_) return;
            failure_ = reason;
            key = verifiedKey_;
        }
        changed_.notify_all();
        // 自检期间的失败由 create 连同原因一起记录。
        if (key.empty()) return;
        verifiedEncoders().remove(key);
        log::warn(kTag, "硬件编码器 " + name_ + " 出故障：" + reason);
    }

    /** 驱动卡在某次调用里：不再等它。会话由事件线程继续持有，等驱动什么时候返回，由事件线程关闭并释放。 */
    void abandon() {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            abandoned_ = true;
        }
        log::warn(kTag, "硬件编码器 " + name_ + " 关不掉（显卡驱动没有响应），不再等待");
        if (thread_.joinable()) thread_.detach();
    }

    const int width_;
    const int height_;
    const int fps_;
    int bitrateKbps_;
    std::string name_;

    // 声明顺序决定释放顺序（后声明的先释放）：编码器借用设备管理器，要先放掉编码器。
    ComPtr<IMFDXGIDeviceManager> manager_;
    std::vector<ComPtr<ID3D11Texture2D>> inputs_;
    ComPtr<IMFActivate> activate_;
    ComPtr<IMFTransform> transform_;
    ComPtr<ICodecAPI> codec_;
    ComPtr<IMFMediaEventGenerator> events_;
    bool streaming_ = false;
    std::thread thread_;

    // 只在采集线程上访问。
    size_t nextInput_ = 0;
    LONGLONG lastTime_ = -1;
    bool closed_ = false;

    // 只在事件线程上访问（开始之前由 configure 准备）。
    EncodedFrameBuilder builder_;

    /** 两个线程对编码器的调用逐个进行。带超时：驱动卡在里面时，另一个线程不能跟着卡住。 */
    std::timed_mutex callMutex_;

    std::mutex mutex_;  // 以下状态；持有它时不调用编码器，也不调用 sink
    std::condition_variable changed_;
    int credits_ = 0;  // 编码器要了几帧还没给
    std::deque<Pending> pending_;
    uint64_t outputs_ = 0;
    bool lastKeyframe_ = false;
    int errors_ = 0;
    double lastActivity_ = 0;
    bool draining_ = false;
    bool threadDone_ = false;
    bool abandoned_ = false;
    std::string failure_;
    std::string verifiedKey_;

    std::mutex sinkMutex_;  // 持有它调用 sink：close 清空 sink 之后就不会再有调用
    video::EncodedFrameSink sink_;
};

H264EncoderHw::H264EncoderHw(std::shared_ptr<Session> session) : session_(std::move(session)) {}

H264EncoderHw::~H264EncoderHw() { stop(); }

std::unique_ptr<H264EncoderHw> H264EncoderHw::create(ID3D11Device *device, int width, int height, int fps, int bitrateKbps,
                                                     video::EncodedFrameSink sink) {
    const AdapterInfo adapter = describeAdapter(device);
    if (adapter.software || adapter.name.empty()) {
        log::info(kTag, "没有安装显卡驱动，用不了硬件编码");
        return nullptr;
    }
    const std::vector<Candidate> candidates = findEncoders(adapter);
    if (candidates.empty()) log::info(kTag, "显卡 " + adapter.name + " 没有 H.264 硬件编码器");
    for (const Candidate &candidate : candidates) {
        const std::string key = std::to_string(adapter.luid.HighPart) + ":" + std::to_string(adapter.luid.LowPart) + "/" +
                                candidate.name + "/" + sizeText(width, height);
        const double started = monotonicSeconds();
        const auto session = std::make_shared<Session>(width, height, fps, bitrateKbps);
        std::string reason;
        bool usable = Session::open(session, candidate, device, adapter, reason);
        const bool verified = usable && verifiedEncoders().contains(key);
        if (usable && !verified) usable = session->selfTest(reason);
        if (!usable) {
            session->close();
            log::warn(kTag, "硬件编码器 " + candidate.name + "（显卡 " + adapter.name + "，" + sizeText(width, height) + "）不能用：" + reason);
            continue;
        }
        if (!verified) verifiedEncoders().add(key);
        session->attach(std::move(sink), key);
        log::info(kTag, "H.264 硬件编码器已创建（" + candidate.name + "，显卡 " + adapter.name + "，" + sizeText(width, height) + "，" +
                            std::to_string(fps) + " fps，" + std::to_string(bitrateKbps) + " kbps，准备用时 " +
                            std::to_string(static_cast<int>((monotonicSeconds() - started) * 1000)) + " ms）");
        return std::unique_ptr<H264EncoderHw>(new H264EncoderHw(session));
    }
    return nullptr;
}

bool H264EncoderHw::ready() { return session_ && session_->ready(); }

void H264EncoderHw::waitReady(double timeoutSeconds) {
    if (session_) session_->waitReady(timeoutSeconds);
}

bool H264EncoderHw::failed() { return !session_ || session_->failed(); }

ID3D11Texture2D *H264EncoderHw::nextInput() { return session_ ? session_->nextInput() : nullptr; }

bool H264EncoderHw::encode(double timestampSeconds, bool forceKeyframe) {
    return session_ && session_->encode(timestampSeconds, forceKeyframe);
}

bool H264EncoderHw::setBitrate(int bitrateKbps) { return session_ && session_->setBitrate(bitrateKbps); }

std::string H264EncoderHw::name() const { return session_ ? session_->name() : std::string(); }

void H264EncoderHw::stop() {
    if (!session_) return;
    session_->close();
    session_.reset();
}

}  // namespace gorc::win
