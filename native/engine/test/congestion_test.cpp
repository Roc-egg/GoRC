// 拥塞控制的纯逻辑部分（docs/04 §4、§12.2）：传输层反馈的编解码，以及带宽估计在仿真链路上的闭环行为。
// 仿真：发送端按估计值出 60 fps 的帧、按节奏发包 → 瓶颈（固定速率、有限队列）→ 传播延迟 → 接收端每 50 ms 回反馈。
#include <cmath>
#include <cstdio>
#include <deque>
#include <functional>
#include <map>
#include <random>
#include <string>
#include <vector>

#include "cc/bandwidth_estimator.hpp"
#include "rtp/twcc.hpp"

using gorc::cc::BandwidthEstimator;
using gorc::cc::PacketResult;
using namespace gorc::rtp;

namespace {

int failures = 0;

void expect(bool condition, const std::string &message) {
    if (condition) return;
    std::fprintf(stderr, "失败：%s\n", message.c_str());
    ++failures;
}

// ---- 传输层反馈 ----------------------------------------------------------------------------------

void roundTrip(uint16_t base, const std::vector<std::optional<int64_t>> &arrivals, const std::string &name) {
    std::vector<uint8_t> packet;
    const size_t written = encodeTwcc(0x12345678, 9, base, arrivals, packet);
    expect(written == arrivals.size() && packet.size() % 4 == 0, name + "：长度是 4 的倍数且全部写入");
    const auto decoded = decodeTwcc(packet.data(), packet.size());
    expect(decoded.has_value(), name + "：能解码");
    if (!decoded) return;
    expect(decoded->baseSequence == base && decoded->arrivals.size() == arrivals.size(), name + "：序号与个数一致");
    std::optional<int64_t> shift;  // 参考时间只有 24 位，绝对值会回绕，差值必须一致
    for (size_t i = 0; i < arrivals.size() && i < decoded->arrivals.size(); ++i) {
        expect(arrivals[i].has_value() == decoded->arrivals[i].has_value(), name + "：到没到一致");
        if (!arrivals[i] || !decoded->arrivals[i]) continue;
        const int64_t difference = *decoded->arrivals[i] - *arrivals[i];
        if (!shift) shift = difference;
        expect(std::llabs(difference - *shift) <= 250, name + "：到达时刻误差不超过一个刻度");
    }
    // 截短到任何长度都不能越界，也不能给出个数不对的结果。
    for (size_t size = 0; size < packet.size(); ++size) {
        const auto partial = decodeTwcc(packet.data(), size);
        if (partial) expect(partial->arrivals.size() == arrivals.size(), name + "：截短的报文");
    }
}

void testFeedbackFormat() {
    roundTrip(1000, {int64_t{5000000}}, "单个包");
    std::vector<std::optional<int64_t>> steady;
    for (int i = 0; i < 60; ++i) steady.emplace_back(123456789 + i * 1000);
    roundTrip(65500, steady, "连续到达、序号回绕");
    std::mt19937 random(3);
    std::vector<std::optional<int64_t>> mixed{int64_t{9000000000}};
    int64_t now = 9000000000;
    for (int i = 0; i < 300; ++i) {
        now += static_cast<int64_t>(random() % 90000) - 20000;  // 有乱序（负差值）与大间隔
        if (random() % 4 == 0) {
            mixed.emplace_back(std::nullopt);
        } else {
            mixed.emplace_back(now);
        }
    }
    mixed.emplace_back(now + 5);
    roundTrip(7, mixed, "混合");
    std::vector<uint8_t> packet;
    expect(encodeTwcc(1, 0, 5, {int64_t{1000}, int64_t{20000000}}, packet) == 1, "相差超过 8 秒表示不了：只写前一个");

    // 1 比特状态向量：我们不生成，浏览器会用。头 + 基准 1、3 个包（到、没到、到）+ 两个小差值 + 填充。
    const uint8_t oneBit[] = {0xAF, 205, 0, 5, 0, 0, 0, 1, 0, 0, 0, 1, 0, 1, 0, 3, 0, 0, 2, 0, 0xA8, 0x00, 4, 8};
    const auto decoded = decodeTwcc(oneBit, sizeof(oneBit));
    expect(decoded && decoded->arrivals.size() == 3 && decoded->arrivals[0] == int64_t{128000 + 1000} && !decoded->arrivals[1] &&
               decoded->arrivals[2] == int64_t{128000 + 3000},
           "1 比特状态向量");
}

void testRecorder() {
    TwccRecorder recorder;
    std::vector<uint8_t> packet;
    recorder.record(10, 1000000);
    expect(recorder.poll(1, 1000000, packet), "第一个包立即反馈");
    recorder.record(11, 1010000);
    recorder.record(13, 1020000);
    expect(!recorder.poll(1, 1020000, packet), "没到 50 ms 不反馈");
    expect(recorder.poll(1, 1051000, packet), "到 50 ms 反馈");
    auto decoded = decodeTwcc(packet.data(), packet.size());
    expect(decoded && decoded->baseSequence == 11 && decoded->arrivals.size() == 3 && !decoded->arrivals[1], "12 报成没到");
    recorder.record(12, 1060000);
    expect(recorder.poll(1, 1110000, packet), "迟到的包触发重报");
    decoded = decodeTwcc(packet.data(), packet.size());
    expect(decoded && decoded->baseSequence == 12 && decoded->arrivals[0].has_value(), "从迟到的包开始重报");
    expect(!recorder.poll(1, 1300000, packet), "没有新包不反馈");
}

void testExtension() {
    size_t offset = 0;
    std::vector<uint8_t> plain{0x80, 96, 0, 1, 0, 0, 0, 1, 0, 0, 0, 2, 0x41, 7, 8, 9};
    std::vector<uint8_t> tagged = withTwccExtension(plain.data(), plain.size(), 5, offset);
    tagged[offset] = 0x12;
    tagged[offset + 1] = 0x34;
    auto found = findRtpExtension(tagged.data(), tagged.size(), 5, 2);
    expect(found == offset && std::equal(plain.begin() + 12, plain.end(), tagged.end() - 4), "没有扩展头时加上，负载不变");
    // 再加一个：已有扩展头时接在后面，两个都读得到。
    size_t second = 0;
    const std::vector<uint8_t> both = withTwccExtension(tagged.data(), tagged.size(), 6, second);
    expect(findRtpExtension(both.data(), both.size(), 5, 2) == offset && findRtpExtension(both.data(), both.size(), 6, 2) == second, "已有扩展头");
    expect(!findRtpExtension(both.data(), both.size(), 7, 2) && !findRtpExtension(plain.data(), plain.size(), 5, 2), "没有该扩展");
    for (size_t size = 0; size < both.size(); ++size) {
        findRtpExtension(both.data(), size, 6, 2);
        withTwccExtension(both.data(), size, 3, second);
    }
}

// ---- 闭环仿真 ------------------------------------------------------------------------------------

struct Link {
    std::function<int(double)> kbps;  // 随时间（秒）变化的瓶颈
    int oneWayMicros = 15000;
    int queueMillis = 300;            // 路由器队列能排多久，超出丢弃
    double loss = 0;                  // 与拥塞无关的随机丢包
    int jitterMicros = 0;
    /** 信道繁忙的 Wi-Fi：每隔几十到两百毫秒停一下，攒着的包随后一起放出来；带宽并没有变窄。值为最长停多久。 */
    int stallMicros = 0;
    int stallGapMicros = 200000;  // 两次停顿之间最长隔多久
    bool lan = false;
};

struct Point {
    double seconds;
    int estimate;
    double delayMillis;  // 该时刻到达的包在队列里等了多久
    double loss;
};

/** demand：编码器在给定估计下实际产出的码率（画面静止时远低于估计）。 */
std::vector<Point> simulate(const Link &link, int startKbps, int maxKbps, double seconds, const std::function<double(double, int)> &demand) {
    BandwidthEstimator estimator(startKbps, maxKbps);
    estimator.configure(startKbps, maxKbps, link.lan);
    std::mt19937 random(99);
    auto uniform = [&] { return std::uniform_real_distribution<double>(0, 1)(random); };
    struct InFlight {
        int64_t sequence;
        PacketResult result;
    };
    std::multimap<int64_t, InFlight> arriving;          // 到达时刻 → 包
    std::vector<InFlight> received;                     // 接收端攒着待反馈
    std::map<int64_t, PacketResult> history;
    std::deque<std::pair<int64_t, std::vector<InFlight>>> feedback;  // 反馈到达发送端的时刻
    std::vector<Point> points;
    std::deque<int> queue;
    int64_t sequence = 0;
    int64_t reported = 0;
    double budget = 0;
    double linkFree = 0;
    double carry = 0;
    double lastDelay = 0;
    double probeUntil = 0;
    int probeKbps = 0;
    std::mt19937 stallRandom(7);
    double nextStall = 0;
    constexpr int64_t kStep = 1000;
    for (int64_t now = 0; now < static_cast<int64_t>(seconds * 1e6); now += kStep) {
        const double t = static_cast<double>(now) / 1e6;
        const int estimate = estimator.availableKbps();
        if (link.stallMicros > 0 && static_cast<double>(now) >= nextStall) {
            const double share = std::uniform_real_distribution<double>(0.1, 1)(stallRandom);
            linkFree = std::max(linkFree, static_cast<double>(now)) + share * link.stallMicros;
            nextStall = linkFree + std::uniform_real_distribution<double>(0.1, 1)(stallRandom) * link.stallGapMicros;
        }
        if (now % 16000 == 0) {
            carry += demand(t, estimate) * 1000 / 8 * 0.016;
            while (carry >= 1200) {
                queue.push_back(1200);
                carry -= 1200;
            }
            if (carry > 200) {
                queue.push_back(static_cast<int>(carry));
                carry = 0;
            }
        }
        if (probeKbps == 0) {
            probeKbps = estimator.wantProbe(now);
            if (probeKbps != 0) probeUntil = static_cast<double>(now) + 15000;
        }
        const bool probing = probeKbps != 0 && static_cast<double>(now) < probeUntil;
        if (!probing) probeKbps = 0;
        const bool calm = estimator.lastDecrease() == 0 || now - estimator.lastDecrease() > 2000000;
        const double paceKbps = probing ? probeKbps : std::max(500.0, estimate * (estimator.queueing() ? 1.0 : link.lan && calm ? 4.0 : 1.5));
        budget = std::min(budget + paceKbps * static_cast<double>(kStep) / 8000, paceKbps * 5000 / 8000);
        while (budget > 0 && (!queue.empty() || probing)) {
            const int bytes = queue.empty() ? 270 : queue.front();
            if (!queue.empty()) queue.pop_front();
            budget -= bytes;
            PacketResult packet{now, 0, bytes, probing ? estimator.probeId() : 0, false};
            history[sequence] = packet;
            const double start = std::max(static_cast<double>(now), linkFree);
            const double waited = start - static_cast<double>(now);
            if (waited < link.queueMillis * 1000.0 && uniform() >= link.loss) {
                linkFree = start + bytes * 8000.0 / link.kbps(t);
                const auto arrival = static_cast<int64_t>(linkFree) + link.oneWayMicros + static_cast<int64_t>(uniform() * link.jitterMicros);
                packet.arrived = arrival;
                packet.received = true;
                arriving.emplace(arrival, InFlight{sequence, packet});
            }
            ++sequence;
        }
        while (!arriving.empty() && arriving.begin()->first <= now) {
            const InFlight &packet = arriving.begin()->second;
            lastDelay = static_cast<double>(packet.result.arrived - packet.result.sent - link.oneWayMicros) / 1000;
            received.push_back(packet);
            arriving.erase(arriving.begin());
        }
        if (now % 50000 == 0 && !received.empty()) {
            feedback.emplace_back(now + link.oneWayMicros, std::move(received));
            received.clear();
        }
        while (!feedback.empty() && feedback.front().first <= now) {
            int64_t highest = 0;
            for (const InFlight &packet : feedback.front().second) {
                highest = std::max(highest, packet.sequence);
                history[packet.sequence] = packet.result;
            }
            std::vector<PacketResult> results;
            for (; reported <= highest; ++reported) results.push_back(history[reported]);
            estimator.onFeedback(results, now);
            feedback.pop_front();
        }
        estimator.onTick(now, !queue.empty());
        if (now % 100000 == 0) points.push_back({t, estimator.availableKbps(), lastDelay, estimator.lossRate()});
    }
    return points;
}

double average(const std::vector<Point> &points, double from, double to, const std::function<double(const Point &)> &value) {
    double sum = 0;
    int count = 0;
    for (const Point &point : points) {
        if (point.seconds < from || point.seconds >= to) continue;
        sum += value(point);
        ++count;
    }
    return count == 0 ? 0 : sum / count;
}

double estimateBetween(const std::vector<Point> &points, double from, double to) {
    return average(points, from, to, [](const Point &p) { return p.estimate; });
}
double delayBetween(const std::vector<Point> &points, double from, double to) {
    return average(points, from, to, [](const Point &p) { return p.delayMillis; });
}

void report(const std::string &name, const std::vector<Point> &points, const std::vector<double> &times) {
    std::printf("%s：", name.c_str());
    for (const double time : times) {
        for (const Point &point : points) {
            if (point.seconds >= time) {
                std::printf(" %.0fs=%.1fM/%.0fms", time, point.estimate / 1000.0, point.delayMillis);
                break;
            }
        }
    }
    std::printf("\n");
}

/** 画面一直在变：编码器用满九成估计带宽，封顶 [cap]。 */
std::function<double(double, int)> busy(double cap) {
    return [cap](double, int estimate) { return std::min(estimate * 0.9, cap); };
}

void testSteadyLinks() {
    // 家庭宽带 50 Mbps：从 6 Mbps 起步，靠探测几秒内用上大部分带宽，不排队。
    Link home{[](double) { return 50000; }};
    home.loss = 0.001;
    home.jitterMicros = 3000;
    auto points = simulate(home, 6000, 45000, 20, busy(40000));
    report("50 Mbps", points, {1, 2, 3, 5, 10, 19});
    expect(estimateBetween(points, 5, 20) > 25000, "50 Mbps：5 秒后应用上一半以上");
    expect(delayBetween(points, 5, 20) < 30, "50 Mbps：不应持续排队");

    // 弱网 3 Mbps、丢包 3%：起步 6 Mbps 已经过载，要降下来并守住可用的码率。
    Link weak{[](double) { return 3000; }, 60000};
    weak.loss = 0.03;
    weak.jitterMicros = 15000;
    points = simulate(weak, 6000, 45000, 30, busy(40000));
    report("3 Mbps 丢包 3%", points, {1, 2, 5, 10, 20, 29});
    expect(estimateBetween(points, 5, 30) > 1200 && estimateBetween(points, 5, 30) < 3600, "弱网：应在瓶颈附近");
    expect(delayBetween(points, 5, 30) < 120, "弱网：排队不应持续累积");
}

void testSuddenDrop() {
    // docs/04 §12.2“带宽骤降”：50 → 5 Mbps，1 秒内收敛，2 秒内延迟回落；恢复后要能重新升上去。
    Link link{[](double t) { return t < 10 || t >= 25 ? 50000 : 5000; }};
    link.jitterMicros = 2000;
    const auto points = simulate(link, 20000, 45000, 45, busy(30000));
    report("50→5→50 Mbps", points, {9, 10.5, 11, 12, 15, 24, 27, 30, 35, 44});
    expect(estimateBetween(points, 11.0, 12.0) < 6500, "骤降后 1 秒内降到瓶颈附近");
    expect(delayBetween(points, 13, 25) < 60, "骤降后不留累积延迟");
    expect(estimateBetween(points, 15, 25) > 2500, "不应降过头");
    expect(estimateBetween(points, 38, 45) > 15000, "带宽恢复后能升回来");
}

void testRandomLossIsNotCongestion() {
    // Wi-Fi 的零星丢包由重传补齐，不应当成拥塞降速。
    Link wifi{[](double) { return 200000; }, 2000};
    wifi.loss = 0.01;
    wifi.jitterMicros = 4000;
    const auto points = simulate(wifi, 30000, 70000, 20, busy(27000));
    report("局域网丢包 1%", points, {1, 5, 10, 19});
    double lowest = 1e9;
    for (const Point &point : points) lowest = std::min(lowest, static_cast<double>(point.estimate));
    expect(lowest >= 27000, "局域网：零星丢包与抖动不应降速（最低 " + std::to_string(static_cast<int>(lowest)) + "）");
}

void testBusyWifiIsNotCongestion() {
    // 真机上遇到过（2026-12-23）：信号满格、不丢包，但信道占用八成，包一阵一阵地到。估计从 30 Mbps 一路误降到 300 kbps，几分钟回不来。
    // 停顿的长度与间隔取自同一个 Wi-Fi 上实测的延迟：中位数二十几到四十几毫秒，一成超过 85～139 ms。
    for (const int stall : {40000, 100000, 150000}) {
        Link wifi{[](double) { return 150000; }, 3000};
        wifi.jitterMicros = 2000;
        wifi.stallMicros = stall;
        wifi.stallGapMicros = 60000;
        wifi.lan = true;
        const std::string name = "繁忙的 Wi-Fi，最长停 " + std::to_string(stall / 1000) + " ms";
        auto points = simulate(wifi, 30000, 90000, 120, busy(27000));
        report(name, points, {1, 5, 10, 20, 40, 60, 90, 119});
        double lowest = 1e9;
        for (const Point &point : points) lowest = std::min(lowest, static_cast<double>(point.estimate));
        expect(lowest > 15000, name + "：不应误降（最低 " + std::to_string(static_cast<int>(lowest)) + "）");
        // 真的断过一下、估计掉到底之后：要能自己探回来，不能困在低速。
        points = simulate(wifi, 500, 90000, 90, busy(27000));
        report(name + "，从 500 kbps 起", points, {1, 5, 10, 20, 40, 60, 89});
        expect(estimateBetween(points, 40, 90) > 20000, name + "：应能从谷底恢复");
    }
}

void testInterferedWifiDoesNotCollapse() {
    // 真机上遇到过（2026-12-23）：Wi-Fi 受干扰，连空闲时到路由器的往返都有几百毫秒，还丢包；链路畅通时仍能跑 18 Mbps。原来停顿时的
    // 到达速率被当成带宽，14 Mbps 一步降到 1.5 Mbps；降到 300 kbps 后延迟仍然高，又不停地“再降一次”推迟探测，几分钟回不来。
    for (const double loss : {0.0, 0.05}) {
        Link wifi{[](double) { return 100000; }, 4000};
        wifi.jitterMicros = 2000;
        wifi.stallMicros = 800000;
        wifi.stallGapMicros = 60000;
        wifi.queueMillis = 2500;
        wifi.loss = loss;
        wifi.lan = true;
        const std::string name = "受干扰的 Wi-Fi，最长停 800 ms，丢包 " + std::to_string(static_cast<int>(loss * 100)) + "%";
        auto points = simulate(wifi, 30000, 90000, 90, busy(27000));
        report(name, points, {1, 5, 10, 20, 40, 60, 89});
        double lowest = 1e9;
        for (const Point &point : points) lowest = std::min(lowest, static_cast<double>(point.estimate));
        expect(lowest > 6000, name + "：不应掉到底（最低 " + std::to_string(static_cast<int>(lowest)) + "）");
        points = simulate(wifi, 500, 90000, 60, busy(27000));
        report(name + "，从 500 kbps 起", points, {1, 5, 10, 20, 40, 59});
        expect(estimateBetween(points, 15, 60) > 20000, name + "：应能从谷底恢复");
    }

    // 停顿的同时链路确实只有 5 Mbps：仍要降到瓶颈以下，不能因为“像是干扰”就一直往里灌。
    Link narrow{[](double) { return 5000; }, 4000};
    narrow.stallMicros = 150000;
    narrow.stallGapMicros = 200000;
    narrow.queueMillis = 2500;
    narrow.lan = true;
    auto points = simulate(narrow, 30000, 90000, 60, busy(27000));
    report("时停时走的 5 Mbps Wi-Fi", points, {1, 2, 3, 5, 10, 20, 40, 59});
    expect(estimateBetween(points, 5, 60) < 5000, "时停时走的窄链路：应降到瓶颈以下");
    expect(delayBetween(points, 5, 60) < 250, "时停时走的窄链路：不应越排越长");

    // 队列很短的路由器排不下就丢：丢包要让速率降下来，允许探测不等于无视丢包。
    Link shallow{[](double) { return 10000; }, 4000};
    shallow.queueMillis = 40;
    shallow.lan = true;
    points = simulate(shallow, 30000, 90000, 60, busy(27000));
    report("10 Mbps、队列 40 ms 的局域网", points, {1, 2, 3, 5, 10, 20, 40, 59});
    expect(estimateBetween(points, 5, 60) < 12000 && estimateBetween(points, 5, 60) > 5000, "短队列：应在瓶颈附近");
    expect(average(points, 5, 60, [](const Point &p) { return p.loss; }) < 0.05, "短队列：不应持续丢包");
}

void testIdleScreenKeepsTheEstimate() {
    // 静止画面几乎不发数据：估计既不能掉下去，也不能凭空涨；画面动起来后立即可用。
    Link link{[](double) { return 20000; }};
    link.jitterMicros = 2000;
    const auto points = simulate(link, 6000, 45000, 40, [](double t, int estimate) { return t > 10 && t < 30 ? 50.0 : estimate * 0.9; });
    report("20 Mbps，10–30 秒静止", points, {5, 9, 12, 20, 29, 31, 39});
    expect(estimateBetween(points, 28, 30) > 8000, "静止期间估计不应下跌");
    expect(estimateBetween(points, 20, 30) < 24000, "静止期间估计不应超过实际带宽");
    expect(delayBetween(points, 32, 40) < 40, "画面动起来后不应排队");
}

}  // namespace

int main() {
    testFeedbackFormat();
    testRecorder();
    testExtension();
    testSteadyLinks();
    testSuddenDrop();
    testRandomLossIsNotCongestion();
    testBusyWifiIsNotCongestion();
    testInterferedWifiDoesNotCollapse();
    testIdleScreenKeepsTheEstimate();
    if (failures == 0) std::printf("congestion_test：通过\n");
    return failures == 0 ? 0 : 1;
}
