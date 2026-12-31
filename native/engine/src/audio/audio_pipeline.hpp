// 声音采集与播放的平台接口（docs/04 §10、ADR-045）。全程 48 kHz、双声道交错的 float，一帧 10 ms。
//
// 采集只管把系统正在播放的声音交上来，编码、静音判断与打包在 AudioSender；播放只管声卡要多少给多少，
// 排队、解码与补丢包在 AudioReceiver。各平台实现放在 platform/<平台>/。
#pragma once

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>

namespace gorc::audio {

constexpr int kSampleRate = 48000;
constexpr int kChannels = 2;
constexpr int kFrameSamples = kSampleRate / 100;  // 每声道
constexpr int64_t kFrameMicros = 10'000;

/** 采集到的一段：frames 为每声道的采样数，不必正好一帧；captureMicros 为第一个采样的时刻（引擎时钟）。在采集线程上调用。 */
using CaptureCallback = std::function<void(const float *interleaved, size_t frames, int64_t captureMicros)>;

/** 声卡要 frames 个采样，填满 out。在音频线程上调用，不能阻塞。 */
using RenderCallback = std::function<void(float *out, size_t frames)>;

/** 正在采集；析构即停止，返回后不再有回调。 */
class AudioSource {
public:
    virtual ~AudioSource() = default;
};

/** 正在播放；析构即停止，返回后不再有回调。 */
class AudioSink {
public:
    virtual ~AudioSink() = default;
};

/**
 * 开始采集系统正在播放的声音。失败返回 GORC_ERR_NOT_SUPPORTED / GORC_ERR_PERMISSION_DENIED / GORC_ERR_INTERNAL。
 * 输出设备换了（插耳机）由实现自己跟过去。
 */
int startCapture(CaptureCallback onAudio, std::unique_ptr<AudioSource> &out);

/** 本系统能不能采集播放的声音；不申请权限。 */
bool captureSupported();

/** 开始往默认输出设备放声音；没有输出设备时返回 GORC_ERR_UNAVAILABLE。 */
int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out);

// 诊断与测试：不碰声卡，按时钟产生 440 Hz 的声音 / 取走并丢掉。
std::unique_ptr<AudioSource> startTone(CaptureCallback onAudio);
std::unique_ptr<AudioSink> startDiscard(RenderCallback render);

}  // namespace gorc::audio
