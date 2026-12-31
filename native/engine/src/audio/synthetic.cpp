// 诊断与测试用的音源与播放（audio_pipeline.hpp）：一个线程每 10 ms 走一步，不碰声卡。
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <thread>
#include <utility>

#include "audio/audio_pipeline.hpp"
#include "util/clock.hpp"

namespace gorc::audio {
namespace {

using Frame = std::array<float, kFrameSamples * kChannels>;

/** 每 10 ms 调用一次，析构时等线程结束。 */
class Ticker {
public:
    explicit Ticker(std::function<void()> tick)
        : thread_([this, tick = std::move(tick)] {
              auto next = std::chrono::steady_clock::now();
              while (!stopping_.load()) {
                  tick();
                  next += std::chrono::milliseconds(10);
                  std::this_thread::sleep_until(next);
              }
          }) {}
    ~Ticker() {
        stopping_.store(true);
        thread_.join();
    }

private:
    std::atomic<bool> stopping_{false};
    std::thread thread_;
};

class ToneSource final : public AudioSource {
public:
    explicit ToneSource(CaptureCallback onAudio)
        : ticker_([this, onAudio = std::move(onAudio)] {
              Frame frame;
              for (int i = 0; i < kFrameSamples; ++i) {
                  const auto value = static_cast<float>(0.5 * std::sin(6.283185307179586 * 440 * static_cast<double>(position_++) / kSampleRate));
                  frame[static_cast<size_t>(i) * 2] = value;
                  frame[static_cast<size_t>(i) * 2 + 1] = -value;
              }
              onAudio(frame.data(), kFrameSamples, clock::nowMicros());
          }) {}

private:
    int64_t position_ = 0;
    Ticker ticker_;
};

class DiscardSink final : public AudioSink {
public:
    explicit DiscardSink(RenderCallback render)
        : ticker_([render = std::move(render)] {
              Frame frame;
              render(frame.data(), kFrameSamples);
          }) {}

private:
    Ticker ticker_;
};

}  // namespace

std::unique_ptr<AudioSource> startTone(CaptureCallback onAudio) { return std::make_unique<ToneSource>(std::move(onAudio)); }

std::unique_ptr<AudioSink> startDiscard(RenderCallback render) { return std::make_unique<DiscardSink>(std::move(render)); }

}  // namespace gorc::audio
