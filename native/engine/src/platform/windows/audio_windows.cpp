// Windows 的声音（ADR-045）：WASAPI。采集用默认输出设备的“环回”，得到正在播放的全部声音，不需要权限；播放用共享模式。
// 两边都让系统转成 48 kHz 双声道 float。默认设备换了（插耳机、切换输出）或被拔掉时重新打开。
#include "platform/windows/win_common.hpp"

#include <audioclient.h>
#include <avrt.h>
#include <mmdeviceapi.h>

#include <algorithm>
#include <atomic>
#include <future>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::audio {
namespace {

using win::ComPtr;

constexpr const char *kTag = "audio";
constexpr REFERENCE_TIME kCaptureBuffer = 2'000'000;  // 200 ms，单位 100 ns
constexpr REFERENCE_TIME kRenderBuffer = 300'000;     // 30 ms
constexpr DWORD kWaitMillis = 20;
constexpr DWORD kReopenMillis = 1000;
constexpr int64_t kDeviceCheckMicros = 1'000'000;

struct CloseHandleOnExit {
    void operator()(HANDLE handle) const { CloseHandle(handle); }
};
using Event = std::unique_ptr<void, CloseHandleOnExit>;

struct FreeTaskMemory {
    void operator()(wchar_t *text) const { CoTaskMemFree(text); }
};

WAVEFORMATEXTENSIBLE floatStereo() {
    WAVEFORMATEXTENSIBLE format{};
    format.Format.wFormatTag = WAVE_FORMAT_EXTENSIBLE;
    format.Format.nChannels = kChannels;
    format.Format.nSamplesPerSec = kSampleRate;
    format.Format.wBitsPerSample = 32;
    format.Format.nBlockAlign = kChannels * sizeof(float);
    format.Format.nAvgBytesPerSec = kSampleRate * format.Format.nBlockAlign;
    format.Format.cbSize = sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX);
    format.Samples.wValidBitsPerSample = 32;
    format.dwChannelMask = SPEAKER_FRONT_LEFT | SPEAKER_FRONT_RIGHT;
    // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT；直接写出来，不为一个常量链接 ksuser。
    format.SubFormat = {0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
    return format;
}

/** 打开着的默认输出设备；采集与播放只有服务接口不同。 */
struct Endpoint {
    std::wstring id;
    ComPtr<IAudioClient> client;
    ComPtr<IAudioCaptureClient> capture;
    ComPtr<IAudioRenderClient> render;
    UINT32 bufferFrames = 0;
};

std::wstring idOf(IMMDevice *device) {
    wchar_t *raw = nullptr;
    if (FAILED(device->GetId(&raw)) || raw == nullptr) return {};
    const std::unique_ptr<wchar_t, FreeTaskMemory> text(raw);
    return text.get();
}

/** 一个线程，开着默认输出设备，直到析构。 */
class Worker {
public:
    Worker(CaptureCallback onAudio, RenderCallback render)
        : onAudio_(std::move(onAudio)),
          render_(std::move(render)),
          stop_(CreateEventW(nullptr, TRUE, FALSE, nullptr)),
          ready_(CreateEventW(nullptr, FALSE, FALSE, nullptr)) {}

    ~Worker() {
        if (!thread_.joinable()) return;
        SetEvent(stop_.get());
        thread_.join();
    }

    /** 等到第一次打开有了结果。 */
    int start() {
        if (!stop_ || !ready_) return GORC_ERR_INTERNAL;
        std::promise<int> first;
        auto result = first.get_future();
        thread_ = std::thread([this, first = std::move(first)]() mutable { run(std::move(first)); });
        return result.get();
    }

private:
    bool stopping() const { return WaitForSingleObject(stop_.get(), 0) == WAIT_OBJECT_0; }

    void run(std::promise<int> first) {
        const win::ComApartment apartment;
        DWORD taskIndex = 0;
        const HANDLE task = AvSetMmThreadCharacteristicsW(L"Audio", &taskIndex);
        ComPtr<IMMDeviceEnumerator> devices;
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&devices));
        Endpoint endpoint;
        if (SUCCEEDED(hr)) hr = open(devices.Get(), endpoint);
        // 一开始就打不开（没有声卡）：告诉调用方，由它决定以后再试。
        first.set_value(SUCCEEDED(hr) ? GORC_OK : GORC_ERR_UNAVAILABLE);
        if (FAILED(hr)) {
            log::warn(kTag, "打不开声音设备：" + win::hresultText(hr));
        } else {
            while (!stopping()) {
                hr = pump(devices.Get(), endpoint);
                if (stopping()) break;
                endpoint = {};
                log::info(kTag, "声音设备变了，重新打开（" + win::hresultText(hr) + "）");
                while (WaitForSingleObject(stop_.get(), kReopenMillis) != WAIT_OBJECT_0) {
                    if (SUCCEEDED(open(devices.Get(), endpoint))) break;
                    endpoint = {};
                }
            }
        }
        endpoint = {};
        devices.Reset();
        if (task != nullptr) AvRevertMmThreadCharacteristics(task);
    }

    HRESULT open(IMMDeviceEnumerator *devices, Endpoint &out) {
        ComPtr<IMMDevice> device;
        HRESULT hr = devices->GetDefaultAudioEndpoint(eRender, eConsole, &device);
        if (FAILED(hr)) return hr;
        out.id = idOf(device.Get());
        hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, reinterpret_cast<void **>(out.client.ReleaseAndGetAddressOf()));
        if (FAILED(hr)) return hr;
        const WAVEFORMATEXTENSIBLE format = floatStereo();
        const DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY |
                            (onAudio_ ? AUDCLNT_STREAMFLAGS_LOOPBACK : 0);
        hr = out.client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, onAudio_ ? kCaptureBuffer : kRenderBuffer, 0, &format.Format, nullptr);
        if (SUCCEEDED(hr)) hr = out.client->SetEventHandle(ready_.get());
        if (SUCCEEDED(hr)) hr = out.client->GetBufferSize(&out.bufferFrames);
        if (SUCCEEDED(hr)) {
            hr = onAudio_ ? out.client->GetService(IID_PPV_ARGS(&out.capture)) : out.client->GetService(IID_PPV_ARGS(&out.render));
        }
        // 播放先填满一次，开头不会因为来不及而断一下。
        if (SUCCEEDED(hr) && render_) hr = fill(out);
        if (SUCCEEDED(hr)) hr = out.client->Start();
        return hr;
    }

    /** 一直采或一直放，直到要停、出错或默认设备换了（返回 S_FALSE）。 */
    HRESULT pump(IMMDeviceEnumerator *devices, Endpoint &endpoint) {
        const HANDLE waits[] = {stop_.get(), ready_.get()};
        int64_t checked = clock::nowMicros();
        while (true) {
            // 环回在没有声音时不会触发事件，超时了也去看一眼。
            if (WaitForMultipleObjects(2, waits, FALSE, kWaitMillis) == WAIT_OBJECT_0) return S_OK;
            const HRESULT hr = onAudio_ ? drain(endpoint) : fill(endpoint);
            if (FAILED(hr)) return hr;
            const int64_t now = clock::nowMicros();
            if (now - checked < kDeviceCheckMicros) continue;
            checked = now;
            ComPtr<IMMDevice> current;
            if (SUCCEEDED(devices->GetDefaultAudioEndpoint(eRender, eConsole, &current)) && idOf(current.Get()) != endpoint.id) return S_FALSE;
        }
    }

    HRESULT drain(Endpoint &endpoint) {
        while (true) {
            UINT32 frames = 0;
            HRESULT hr = endpoint.capture->GetNextPacketSize(&frames);
            if (FAILED(hr) || frames == 0) return hr;
            BYTE *data = nullptr;
            DWORD flags = 0;
            hr = endpoint.capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
            if (FAILED(hr)) return hr;
            const int64_t captured = clock::nowMicros() - static_cast<int64_t>(frames) * 1'000'000 / kSampleRate;
            if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0) {
                // 标了静音时缓冲里的内容没有意义。
                silence_.assign(static_cast<size_t>(frames) * kChannels, 0.0f);
                onAudio_(silence_.data(), frames, captured);
            } else {
                onAudio_(reinterpret_cast<const float *>(data), frames, captured);
            }
            hr = endpoint.capture->ReleaseBuffer(frames);
            if (FAILED(hr)) return hr;
        }
    }

    HRESULT fill(Endpoint &endpoint) {
        UINT32 queued = 0;
        HRESULT hr = endpoint.client->GetCurrentPadding(&queued);
        if (FAILED(hr)) return hr;
        const UINT32 frames = endpoint.bufferFrames - std::min(queued, endpoint.bufferFrames);
        if (frames == 0) return S_OK;
        BYTE *data = nullptr;
        hr = endpoint.render->GetBuffer(frames, &data);
        if (FAILED(hr)) return hr;
        render_(reinterpret_cast<float *>(data), frames);
        return endpoint.render->ReleaseBuffer(frames, 0);
    }

    const CaptureCallback onAudio_;
    const RenderCallback render_;
    const Event stop_;
    const Event ready_;
    std::vector<float> silence_;
    std::thread thread_;
};

class WindowsSource final : public AudioSource {
public:
    explicit WindowsSource(CaptureCallback onAudio) : worker_(std::move(onAudio), nullptr) {}
    int start() { return worker_.start(); }

private:
    Worker worker_;
};

class WindowsSink final : public AudioSink {
public:
    explicit WindowsSink(RenderCallback render) : worker_(nullptr, std::move(render)) {}
    int start() { return worker_.start(); }

private:
    Worker worker_;
};

}  // namespace

bool captureSupported() { return true; }

int startCapture(CaptureCallback onAudio, std::unique_ptr<AudioSource> &out) {
    auto source = std::make_unique<WindowsSource>(std::move(onAudio));
    const int result = source->start();
    if (result == GORC_OK) out = std::move(source);
    return result;
}

int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out) {
    auto sink = std::make_unique<WindowsSink>(std::move(render));
    const int result = sink->start();
    if (result == GORC_OK) out = std::move(sink);
    return result;
}

}  // namespace gorc::audio
