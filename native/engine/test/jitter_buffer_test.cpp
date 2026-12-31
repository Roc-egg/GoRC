// 声音抖动缓冲（docs/04 §10）：用仿真的到达时刻跑，逐帧核对放了哪一个包、延迟多少、补了几帧。
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <functional>
#include <map>
#include <random>
#include <vector>

#include "audio/jitter_buffer.hpp"

namespace {

using gorc::audio::JitterBuffer;
using Step = JitterBuffer::Step;

int failures = 0;

void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "通过" : "失败", what);
    if (!ok) ++failures;
}

/** 对方每 10 ms 发一个包，内容是它的编号；[arrival] 给出到达时刻（微秒），负数表示丢了。声卡每 10 ms 取一帧。 */
struct Simulation {
    int packets = 0;
    std::function<int64_t(int)> arrival;
    std::function<uint32_t(int)> timestamp = [](int i) { return static_cast<uint32_t>(i * 480); };
    uint16_t firstSequence = 0;
    double playbackStep = 10'000;  // 声卡的时钟可以快一点或慢一点

    struct Played {
        Step step;
        int first = -1;
        int second = -1;
        int64_t at = 0;
    };
    std::vector<Played> played;
    JitterBuffer::Stats stats;

    void run(int64_t until) {
        std::multimap<int64_t, int> arrivals;
        for (int i = 0; i < packets; ++i) {
            const int64_t at = arrival(i);
            if (at >= 0) arrivals.emplace(at, i);
        }
        JitterBuffer buffer;
        auto next = arrivals.begin();
        for (double clock = 0; clock < static_cast<double>(until); clock += playbackStep) {
            const auto now = static_cast<int64_t>(clock);
            for (; next != arrivals.end() && next->first <= now; ++next) {
                const int i = next->second;
                const uint8_t data[2] = {static_cast<uint8_t>(i & 0xFF), static_cast<uint8_t>(i >> 8)};
                buffer.insert(static_cast<uint16_t>(firstSequence + i), timestamp(i), data, sizeof data, next->first);
            }
            const auto output = buffer.next(now);
            const auto id = [](const std::vector<uint8_t> &data) { return data.size() == 2 ? data[0] | (data[1] << 8) : -1; };
            played.push_back({output.step, id(output.payload), id(output.second), now});
        }
        stats = buffer.stats();
    }

    /** 放出来的包都按顺序、不重复。 */
    bool ordered() const {
        int last = -1;
        for (const Played &frame : played) {
            for (const int id : {frame.first, frame.second}) {
                if (id < 0) continue;
                if (id <= last) return false;
                last = id;
            }
        }
        return true;
    }

    int count(Step step) const {
        return static_cast<int>(std::count_if(played.begin(), played.end(), [step](const Played &frame) { return frame.step == step; }));
    }

    /** 从发出到放出来平均多久（毫秒），只看 [from] 之后的。 */
    double averageDelay(int from) const {
        double sum = 0;
        int n = 0;
        for (const Played &frame : played) {
            if (frame.first < from) continue;
            sum += static_cast<double>(frame.at - frame.first * 10'000) / 1000;
            ++n;
        }
        return n > 0 ? sum / n : -1;
    }
};

void steadyNetworkStaysShort() {
    Simulation simulation;
    simulation.packets = 1000;
    simulation.arrival = [](int i) { return i * 10'000LL + 5'000 + i % 3 * 700; };
    simulation.firstSequence = 65'000;  // 途中回绕
    simulation.run(10'000'000);
    check(simulation.ordered() && simulation.count(Step::Packet) >= 990, "网络稳定：按顺序放完");
    check(simulation.stats.concealed == 0 && simulation.stats.lost == 0 && simulation.stats.merged == 0, "一帧也没有补、没有丢");
    check(simulation.averageDelay(100) < 35, "只攒两三帧");
}

void jitterGrowsTheBufferAndCalmShrinksIt() {
    std::mt19937 random(5);
    std::vector<int64_t> jitter(3000);
    for (int i = 0; i < 3000; ++i) jitter[static_cast<size_t>(i)] = i < 1500 ? static_cast<int64_t>(random() % 60'000) : 1'000;
    Simulation simulation;
    simulation.packets = 3000;
    simulation.arrival = [&](int i) { return i * 10'000LL + 5'000 + jitter[static_cast<size_t>(i)]; };
    simulation.run(30'000'000);
    check(simulation.ordered(), "抖动 60 ms：乱序到达，照样按顺序放");
    check(simulation.stats.concealed + simulation.stats.late < 40, "学会攒多少之后就不再断");
    check(simulation.averageDelay(2600) < 40, "网络平静下来，延迟也降回去");
    check(simulation.stats.merged > 3, "靠把两帧叠成一帧赶上");
}

void lossIsConcealedInPlace() {
    Simulation simulation;
    simulation.packets = 500;
    simulation.arrival = [](int i) { return i % 50 == 25 ? -1 : i * 10'000LL + 5'000; };
    simulation.run(5'000'000);
    check(simulation.ordered() && simulation.stats.lost == 10 && simulation.count(Step::Conceal) == 10, "丢一个补一个，不多不少");
}

void stallConcealsBrieflyThenWaits() {
    Simulation simulation;
    simulation.packets = 600;
    // 第 200 个起网络停 400 ms，之后一起到。
    simulation.arrival = [](int i) { return i >= 200 && i < 240 ? 2'405'000LL : i * 10'000LL + 5'000; };
    simulation.run(6'000'000);
    check(simulation.ordered() && simulation.stats.underruns >= 1, "断了以后接得上");
    check(simulation.count(Step::Conceal) <= 12, "只补一小段，不会一直重复");
    check(simulation.averageDelay(560) < 260, "一起到的那些不会让延迟一直停在 400 ms");
}

void pauseIsNotLoss() {
    Simulation simulation;
    simulation.packets = 400;
    // 第 200 个之后安静 2 秒：序号接着，时间戳跳过去。
    simulation.timestamp = [](int i) { return static_cast<uint32_t>((i < 200 ? i : i + 200) * 480); };
    simulation.arrival = [](int i) { return (i < 200 ? i : i + 200) * 10'000LL + 5'000; };
    simulation.run(7'000'000);
    check(simulation.ordered() && simulation.stats.lost == 0, "对方安静了一会儿不算丢包");
    check(simulation.count(Step::Packet) == 400, "前后的声音都完整");
    check(simulation.count(Step::Conceal) <= 10, "开始安静、最后放完，各补几帧");
}

void shortSoundIsNotSwallowed() {
    Simulation simulation;
    simulation.packets = 1;
    simulation.arrival = [](int) { return 5'000LL; };
    simulation.run(500'000);
    check(simulation.count(Step::Packet) == 1, "只有一帧的提示音也放得出来");
}

void clockDriftIsAbsorbed() {
    Simulation simulation;
    simulation.packets = 12'000;
    simulation.arrival = [](int i) { return i * 10'000LL + 5'000; };
    simulation.playbackStep = 10'005;  // 声卡慢万分之五，两分钟差 60 ms
    simulation.run(120'000'000);
    check(simulation.ordered() && simulation.averageDelay(11'000) < 45, "声卡慢一点：不会越攒越多");
    Simulation fast;
    fast.packets = 12'000;
    fast.arrival = simulation.arrival;
    fast.playbackStep = 9'995;
    fast.run(119'000'000);
    check(fast.ordered() && fast.stats.underruns < 12, "声卡快一点：偶尔补一帧，不会一直断");
}

void hostileNumbersDoNotHurt() {
    std::mt19937 random(9);
    JitterBuffer buffer;
    const uint8_t data[1] = {1};
    size_t deepest = 0;
    for (int i = 0; i < 20'000; ++i) {
        buffer.insert(static_cast<uint16_t>(random()), static_cast<uint32_t>(random()), data, 1, i * 500LL);
        if (i % 20 == 0) buffer.next(i * 500LL);
        deepest = std::max(deepest, static_cast<size_t>(buffer.stats().queuedFrames));
    }
    check(deepest <= 60 && buffer.stats().targetFrames <= JitterBuffer::kMaxTarget, "乱来的序号与时间戳：不会越攒越多");
}

}  // namespace

int main() {
    steadyNetworkStaysShort();
    jitterGrowsTheBufferAndCalmShrinksIt();
    lossIsConcealedInPlace();
    stallConcealsBrieflyThenWaits();
    pauseIsNotLoss();
    shortSoundIsNotSwallowed();
    clockDriftIsAbsorbed();
    hostileNumbersDoNotHurt();
    return failures == 0 ? 0 : 1;
}
