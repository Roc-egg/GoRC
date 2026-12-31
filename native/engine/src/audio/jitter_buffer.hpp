// 声音的抖动缓冲（docs/04 §10）：包按序号排队，声卡每要一帧时决定放哪一个、补一个，还是先不出声。
//
// 攒得多就更不怕网络抖动，声音也更晚。这里按最近几秒里包实际晚了多少来定，网络稳就只攒两帧。
// 只有头文件、不涉及解码与线程，便于用仿真的到达时刻测试；加锁由使用者负责。
#pragma once

#include <algorithm>
#include <cstdint>
#include <deque>
#include <limits>
#include <map>
#include <type_traits>
#include <utility>
#include <vector>

namespace gorc::audio {

class JitterBuffer {
public:
    enum class Step {
        Silence,  // 不出声：还没开始、对方没有声音，或断了太久
        Packet,   // 放 payload
        Conceal,  // 缺了一帧，由解码器补
        Merge,    // 攒多了：payload 与 second 叠成一帧，赶上 10 ms
    };

    struct Output {
        Step step = Step::Silence;
        std::vector<uint8_t> payload;
        std::vector<uint8_t> second;
    };

    struct Stats {
        uint64_t received = 0;
        uint64_t late = 0;       // 到得太晚，已经放过去了
        uint64_t lost = 0;       // 一直没等到
        uint64_t concealed = 0;  // 补出来的帧
        uint64_t merged = 0;
        uint64_t underruns = 0;  // 放着放着没有了
        int targetFrames = 0;
        int queuedFrames = 0;
    };

    static constexpr int kMinTarget = 2;
    static constexpr int kMaxTarget = 20;

    void insert(uint16_t sequence, uint32_t timestamp, const uint8_t *data, size_t size, int64_t now) {
        ++stats_.received;
        const int64_t ext = sequence_.unwrap(sequence);
        const int64_t time = timestamp_.unwrap(timestamp);
        noteArrival(time, now);
        if (started_ && ext < expected_) {
            ++stats_.late;
            return;
        }
        packets_.emplace(ext, Packet{time, now, std::vector<uint8_t>(data, data + size)});
        // 播放停着（设备没起来）时不能一直攒下去，只留最新的。
        while (packets_.size() > kMaxQueued) packets_.erase(packets_.begin());
    }

    /** 声卡又要一帧。 */
    Output next(int64_t now) {
        Output output;
        if (!playing_ && !beginIfReady(now)) return output;
        if (packets_.empty()) return underrun();
        const auto front = packets_.begin();
        if (front->first > expected_) return gap(front->first);
        if (front->second.time > expectedTime_ + kFrameTicks / 2) {
            // 序号连着、时间戳跳了：对方刚才没有声音。重新攒够再放。
            rebuffer();
            if (!beginIfReady(now)) return output;
        }
        missing_ = 0;
        output.step = Step::Packet;
        output.payload = take();
        if (tooDeep() && !packets_.empty() && packets_.begin()->first == expected_ &&
            packets_.begin()->second.time == expectedTime_) {
            output.step = Step::Merge;
            output.second = take();
            ++stats_.merged;
            sinceMerge_ = 0;
        }
        return output;
    }

    Stats stats() const {
        Stats result = stats_;
        result.targetFrames = target();
        result.queuedFrames = static_cast<int>(packets_.size());
        return result;
    }

private:
    static constexpr int64_t kFrameTicks = 480;
    static constexpr int64_t kFrameMicros = 10'000;
    static constexpr size_t kMaxQueued = 60;
    /** 突然没有了：最多补这么多帧，再长听起来像卡住的唱片。 */
    static constexpr int kMaxConcealed = 5;
    /** 看最近多少帧里最少攒了多少：偶尔一起到几个不算攒多了。 */
    static constexpr int kDepthWindow = 50;
    static constexpr int kMergeInterval = 20;
    static constexpr int64_t kLatenessWindow = 4'000'000;
    static constexpr int64_t kBaselineWindow = 10'000'000;

    struct Packet {
        int64_t time;     // 采样时钟，已展开
        int64_t arrived;
        std::vector<uint8_t> data;
    };

    /** 把回绕的 16 / 32 位数展开成单调的 64 位。 */
    template <typename Wrapped>
    class Unwrapper {
    public:
        int64_t unwrap(Wrapped value) {
            if (!started_) {
                started_ = true;
                last_ = value;
                return last_;
            }
            using Signed = std::make_signed_t<Wrapped>;
            const auto step = static_cast<Signed>(static_cast<Wrapped>(value - static_cast<Wrapped>(last_)));
            const int64_t result = last_ + step;
            last_ = std::max(last_, result);
            return result;
        }

    private:
        bool started_ = false;
        int64_t last_ = 0;
    };

    /** 滑动窗口里的最大值或最小值。 */
    template <bool Largest>
    class WindowExtreme {
    public:
        void add(int64_t value, int64_t now, int64_t window) {
            while (!values_.empty() && (Largest ? values_.back().second <= value : values_.back().second >= value)) values_.pop_back();
            values_.emplace_back(now, value);
            while (values_.front().first < now - window) values_.pop_front();
        }
        int64_t get(int64_t fallback) const { return values_.empty() ? fallback : values_.front().second; }

    private:
        std::deque<std::pair<int64_t, int64_t>> values_;
    };

    /** 比最近最快的那个包晚了多少。两端时钟有微小的快慢差，所以“最快”也只看最近十秒。 */
    void noteArrival(int64_t time, int64_t now) {
        const int64_t transit = now - time * 1000 / 48;
        fastest_.add(transit, now, kBaselineWindow);
        lateness_.add(transit - fastest_.get(transit), now, kLatenessWindow);
    }

    int target() const {
        const int64_t frames = (lateness_.get(0) + kFrameMicros - 1) / kFrameMicros + 1;
        return static_cast<int>(std::clamp<int64_t>(frames, kMinTarget, kMaxTarget));
    }

    /** 攒够了就开始放；很短的提示音攒不够，等到该放的时候也放。 */
    bool beginIfReady(int64_t now) {
        if (packets_.empty()) return false;
        const auto &front = *packets_.begin();
        const bool enough = static_cast<int>(packets_.size()) >= target();
        if (!enough && now - front.second.arrived < target() * kFrameMicros) return false;
        playing_ = true;
        started_ = true;
        expected_ = front.first;
        expectedTime_ = front.second.time;
        missing_ = 0;
        depths_.clear();
        return true;
    }

    std::vector<uint8_t> take() {
        auto front = packets_.begin();
        std::vector<uint8_t> data = std::move(front->second.data);
        packets_.erase(front);
        advance();
        return data;
    }

    void advance() {
        ++expected_;
        expectedTime_ += kFrameTicks;
    }

    Output underrun() {
        Output output;
        if (missing_ == 0) ++stats_.underruns;
        if (++missing_ > kMaxConcealed) {
            // 没有往前数序号：之后到的不管是接着的还是隔了很久的，都从它开始。
            playing_ = false;
            return output;
        }
        output.step = Step::Conceal;
        ++stats_.concealed;
        return output;
    }

    Output gap(int64_t next) {
        Output output;
        const int64_t distance = next - expected_;
        ++stats_.lost;
        if (distance > kMaxConcealed) {
            stats_.lost += static_cast<uint64_t>(distance - 1);
            rebuffer();
            return output;
        }
        advance();
        output.step = Step::Conceal;
        ++stats_.concealed;
        return output;
    }

    void rebuffer() {
        playing_ = false;
        missing_ = 0;
        if (!packets_.empty()) expected_ = packets_.begin()->first;
    }

    bool tooDeep() {
        depths_.push_back(static_cast<int>(packets_.size()));
        if (depths_.size() > kDepthWindow) depths_.pop_front();
        ++sinceMerge_;
        if (depths_.size() < kDepthWindow || sinceMerge_ < kMergeInterval) return false;
        return *std::min_element(depths_.begin(), depths_.end()) > target();
    }

    Unwrapper<uint16_t> sequence_;
    Unwrapper<uint32_t> timestamp_;
    std::map<int64_t, Packet> packets_;
    WindowExtreme<false> fastest_;
    WindowExtreme<true> lateness_;
    std::deque<int> depths_;
    bool started_ = false;
    bool playing_ = false;
    int64_t expected_ = 0;
    int64_t expectedTime_ = 0;
    int missing_ = 0;
    int sinceMerge_ = 0;
    Stats stats_;
};

}  // namespace gorc::audio
