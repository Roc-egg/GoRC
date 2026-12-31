#include "audio/audio_sender.hpp"

#include <opus.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdlib>

#include "util/log.hpp"

namespace gorc::audio {
namespace {

constexpr const char *kTag = "audio";
constexpr int kBitrate = 96'000;
/** 折中：手机上编一帧也只要几十微秒，再高听不出差别。 */
constexpr int kComplexity = 5;
constexpr size_t kMaxPacket = 1000;
/** 安静这么久才停：说话、按键之间的短暂停顿照样发，免得对方每次都要重新攒缓冲。 */
constexpr int kSilentFramesBeforePause = 20;
constexpr float kSilence = 1.0f / 65536;
/** 采集时刻与按采样数推算的差过这么多，说明中间断过（没有声音时系统可能不给数据）。 */
constexpr int64_t kResyncSamples = kSampleRate / 10;

}  // namespace

void AudioSender::Destroy::operator()(OpusEncoder *encoder) const { opus_encoder_destroy(encoder); }

AudioSender::AudioSender(PacketSink sink) : sink_(std::move(sink)) {
    int error = OPUS_OK;
    encoder_.reset(opus_encoder_create(kSampleRate, kChannels, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error));
    if (error != OPUS_OK || !encoder_) {
        encoder_.reset();
        log::error(kTag, "建不起 Opus 编码器（" + std::to_string(error) + "）");
        return;
    }
    opus_encoder_ctl(encoder_.get(), OPUS_SET_BITRATE(kBitrate));
    opus_encoder_ctl(encoder_.get(), OPUS_SET_COMPLEXITY(kComplexity));
    opus_encoder_ctl(encoder_.get(), OPUS_SET_PACKET_LOSS_PERC(3));
    pending_.reserve(kFrameSamples * kChannels * 4);
}

AudioSender::~AudioSender() = default;

void AudioSender::push(const float *interleaved, size_t frames, int64_t captureMicros) {
    if (frames == 0 || !encoder_) return;
    const int64_t captured = captureMicros * kSampleRate / 1'000'000 - static_cast<int64_t>(pending_.size() / kChannels);
    if (!positioned_ || std::llabs(captured - position_) > kResyncSamples) {
        position_ = positioned_ ? std::max(captured, position_) : captured;
        positioned_ = true;
    }
    pending_.insert(pending_.end(), interleaved, interleaved + frames * kChannels);
    size_t used = 0;
    for (; pending_.size() - used >= static_cast<size_t>(kFrameSamples * kChannels); used += kFrameSamples * kChannels) {
        encode(pending_.data() + used);
        position_ += kFrameSamples;
    }
    pending_.erase(pending_.begin(), pending_.begin() + static_cast<std::ptrdiff_t>(used));
}

void AudioSender::encode(const float *frame) {
    const bool silent = std::all_of(frame, frame + kFrameSamples * kChannels, [](float sample) { return std::fabs(sample) < kSilence; });
    silentFrames_ = silent ? silentFrames_ + 1 : 0;
    if (silentFrames_ > kSilentFramesBeforePause) return;
    std::array<unsigned char, kMaxPacket> packet;
    const int size = opus_encode_float(encoder_.get(), frame, kFrameSamples, packet.data(), static_cast<opus_int32>(packet.size()));
    if (size <= 0) return;
    const auto *bytes = reinterpret_cast<const std::byte *>(packet.data());
    sink_(std::vector<std::byte>(bytes, bytes + size), static_cast<uint32_t>(position_));
}

}  // namespace gorc::audio
