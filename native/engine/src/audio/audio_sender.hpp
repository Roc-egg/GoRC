// 被控端：把采集到的声音切成 10 ms 一帧，编成 Opus（docs/04 §10）。安静的时候不编也不发。
#pragma once

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <vector>

#include "audio/audio_pipeline.hpp"

struct OpusEncoder;

namespace gorc::audio {

class AudioSender {
public:
    /** 编好的一帧与它的 RTP 时间戳（48 kHz）。在采集线程上调用。 */
    using PacketSink = std::function<void(std::vector<std::byte> &&packet, uint32_t timestamp)>;

    explicit AudioSender(PacketSink sink);
    ~AudioSender();
    AudioSender(const AudioSender &) = delete;
    AudioSender &operator=(const AudioSender &) = delete;

    /** 编码器建不起来（内存不足）时为 false。 */
    bool ready() const { return encoder_ != nullptr; }

    /** 只在采集线程上调用。 */
    void push(const float *interleaved, size_t frames, int64_t captureMicros);

private:
    void encode(const float *frame);

    struct Destroy {
        void operator()(OpusEncoder *encoder) const;
    };

    PacketSink sink_;
    std::unique_ptr<OpusEncoder, Destroy> encoder_;
    std::vector<float> pending_;
    /** pending_ 里第一个采样的时刻，按采样数往前推，与系统报的差得多了才重新对上。 */
    int64_t position_ = 0;
    bool positioned_ = false;
    int silentFrames_ = 0;
};

}  // namespace gorc::audio
