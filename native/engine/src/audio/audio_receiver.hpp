// 主控端：收到的 Opus 包排队、解码，声卡要多少给多少（docs/04 §10）。
#pragma once

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>

#include "audio/audio_pipeline.hpp"
#include "audio/jitter_buffer.hpp"

struct OpusDecoder;

namespace gorc::audio {

class AudioReceiver {
public:
    AudioReceiver();
    ~AudioReceiver();
    AudioReceiver(const AudioReceiver &) = delete;
    AudioReceiver &operator=(const AudioReceiver &) = delete;

    bool ready() const { return decoder_ != nullptr; }

    /** 收到一个 RTP 包的负载。在网络线程上调用。 */
    void insert(uint16_t sequence, uint32_t timestamp, const uint8_t *payload, size_t size);

    /** 填满 out。在音频线程上调用。 */
    void render(float *out, size_t frames);

    JitterBuffer::Stats stats() const;

    /** 上次问过之后放出来的最大音量（0–1），只供测试与诊断。 */
    float takePeak() { return peak_.exchange(0.0f); }

private:
    using Frame = std::array<float, kFrameSamples * kChannels>;

    void nextFrame();
    void decode(const std::vector<uint8_t> *payload, Frame &out);

    struct Destroy {
        void operator()(OpusDecoder *decoder) const;
    };

    mutable std::mutex mutex_;  // 保护 buffer_；解码只在音频线程上做，不用锁
    JitterBuffer buffer_;
    std::unique_ptr<OpusDecoder, Destroy> decoder_;
    Frame current_{};
    size_t used_ = kFrameSamples * kChannels;
    std::atomic<float> peak_{0.0f};
};

}  // namespace gorc::audio
