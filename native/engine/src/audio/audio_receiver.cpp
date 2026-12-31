#include "audio/audio_receiver.hpp"

#include <opus.h>

#include <algorithm>
#include <cmath>
#include <string>

#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::audio {

void AudioReceiver::Destroy::operator()(OpusDecoder *decoder) const { opus_decoder_destroy(decoder); }

AudioReceiver::AudioReceiver() {
    int error = OPUS_OK;
    decoder_.reset(opus_decoder_create(kSampleRate, kChannels, &error));
    if (error != OPUS_OK || !decoder_) {
        decoder_.reset();
        log::error("audio", "建不起 Opus 解码器（" + std::to_string(error) + "）");
    }
}

AudioReceiver::~AudioReceiver() = default;

void AudioReceiver::insert(uint16_t sequence, uint32_t timestamp, const uint8_t *payload, size_t size) {
    // 10 ms 的 Opus 不会超过 1275 字节；空包没有意义。
    if (size == 0 || size > 1500) return;
    const int64_t now = clock::nowMicros();
    std::lock_guard<std::mutex> lock(mutex_);
    buffer_.insert(sequence, timestamp, payload, size, now);
}

void AudioReceiver::render(float *out, size_t frames) {
    size_t wanted = frames * kChannels;
    while (wanted > 0) {
        if (used_ == current_.size()) nextFrame();
        const size_t count = std::min(wanted, current_.size() - used_);
        std::copy_n(current_.data() + used_, count, out);
        used_ += count;
        out += count;
        wanted -= count;
    }
}

void AudioReceiver::nextFrame() {
    used_ = 0;
    JitterBuffer::Output output;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        output = buffer_.next(clock::nowMicros());
    }
    switch (output.step) {
        case JitterBuffer::Step::Silence:
            current_.fill(0.0f);
            return;
        case JitterBuffer::Step::Packet:
            decode(&output.payload, current_);
            break;
        case JitterBuffer::Step::Conceal:
            decode(nullptr, current_);
            break;
        case JitterBuffer::Step::Merge: {
            Frame second;
            decode(&output.payload, current_);
            decode(&output.second, second);
            // 从前一帧的开头过渡到后一帧的结尾：与前后都接得上。
            for (int i = 0; i < kFrameSamples; ++i) {
                const float weight = static_cast<float>(i) / kFrameSamples;
                for (int channel = 0; channel < kChannels; ++channel) {
                    const size_t at = static_cast<size_t>(i * kChannels + channel);
                    current_[at] = current_[at] * (1 - weight) + second[at] * weight;
                }
            }
            break;
        }
    }
    float peak = peak_.load();
    for (const float sample : current_) peak = std::max(peak, std::fabs(sample));
    peak_.store(peak);
}

void AudioReceiver::decode(const std::vector<uint8_t> *payload, Frame &out) {
    if (!decoder_) {
        out.fill(0.0f);
        return;
    }
    const int samples = opus_decode_float(decoder_.get(), payload != nullptr ? payload->data() : nullptr,
                                          payload != nullptr ? static_cast<opus_int32>(payload->size()) : 0, out.data(),
                                          kFrameSamples, 0);
    // 内容坏了（来自对方，不能信）或长度不是 10 ms：剩下的补静音。
    const size_t filled = samples > 0 ? static_cast<size_t>(samples) * kChannels : 0;
    if (filled < out.size()) std::fill(out.begin() + static_cast<std::ptrdiff_t>(filled), out.end(), 0.0f);
}

JitterBuffer::Stats AudioReceiver::stats() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return buffer_.stats();
}

}  // namespace gorc::audio
