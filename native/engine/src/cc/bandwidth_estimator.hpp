// 发送端带宽估计（ADR-005，docs/04 §4）：延迟梯度 + 丢包，参数取自 GCC（draft-ietf-rmcat-gcc-02）与 libwebrtc 的趋势线实现。
//
// 思路：发送速率一旦超过瓶颈带宽，包就在路由器里排队，到达间隔比发送间隔越来越长——在丢包之前就能看出来。
// - 延迟：按 5 ms 把包分组，累计“到达间隔 − 发送间隔”，最近 20 组的斜率超过自适应阈值即过载，降到实际到达速率的 85%；
//   Wi-Fi 信道繁忙时包也会一阵一阵地到，趋势线分不清，所以还要求最近连最快的包都比基线慢（standingDelay）才降；
//   链路整个停住过（stalled）时看更长一段时间，一次最多降三成：停住时的到达速率不是带宽；
// - 丢包：超过 10% 按比例降，2%–10% 不增长。Wi-Fi 的零星丢包（< 2%）不影响，由重传补齐；
// - 正常时每秒增长 8%，接近上次过载的速率时放慢；没有真正用到的带宽不能证明它存在，所以不超过实际到达速率的 1.5 倍，
//   画面静止时估计保持不变；
// - 探测（probe）：短时间用填充包以更高的速率发，按到达速率一次跳到位，不必等 8% 慢慢爬。
// 纯逻辑：时间与反馈由调用方传入，用仿真链路做闭环测试（test/congestion_test.cpp）。
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <optional>
#include <vector>

namespace gorc::cc {

/** 一个包的发送与到达（微秒）；两端时钟不同源，只用各自的差值。没到的 received 为 false。 */
struct PacketResult {
    int64_t sent = 0;
    int64_t arrived = 0;
    int bytes = 0;
    int probe = 0;  // 所属的探测簇，0 为普通包
    bool received = false;
};

/** 链路上包到达间隔变化的趋势。 */
class TrendlineDetector {
public:
    enum class Usage { Normal, Overuse, Underuse };

    void add(const PacketResult &packet) {
        if (!current_) {
            current_ = Group{packet.sent, packet.sent, packet.arrived, packet.arrived};
            return;
        }
        if (packet.sent < current_->firstSent) return;  // 早于当前组：乱序，忽略
        // 同一批发出的算一组；瓶颈之后挤在一起到达的（排队后成串放行）也并进来，否则组内噪声会被当成趋势。
        const int64_t sinceArrival = packet.arrived - current_->lastArrived;
        const bool burst = sinceArrival >= 0 && sinceArrival <= kGroupMicros &&
                           (packet.arrived - current_->lastArrived) < (packet.sent - current_->lastSent) &&
                           packet.arrived - current_->firstArrived < kMaxBurstMicros;
        if (packet.sent - current_->firstSent <= kGroupMicros || burst) {
            current_->lastSent = std::max(current_->lastSent, packet.sent);
            current_->lastArrived = std::max(current_->lastArrived, packet.arrived);
            return;
        }
        if (previous_) onGroups(*previous_, *current_);
        previous_ = current_;
        current_ = Group{packet.sent, packet.sent, packet.arrived, packet.arrived};
    }

    Usage usage() const { return usage_; }

    /** 降速之后旧的排队延迟会让趋势继续偏高：从头积累。 */
    void reset() {
        samples_.clear();
        accumulated_ = 0;
        smoothed_ = 0;
        deltas_ = 0;
        overusingMillis_ = -1;
        overusingCount_ = 0;
        previousTrend_ = 0;
        usage_ = Usage::Normal;
        current_.reset();
        previous_.reset();
    }

private:
    static constexpr int64_t kGroupMicros = 5000;
    static constexpr int64_t kMaxBurstMicros = 100000;
    static constexpr size_t kWindow = 20;
    static constexpr double kSmoothing = 0.9;
    static constexpr double kGain = 4.0;
    static constexpr double kOveruseMillis = 10.0;

    struct Group {
        int64_t firstSent;
        int64_t lastSent;
        int64_t firstArrived;
        int64_t lastArrived;
    };
    struct Sample {
        double arrivalMillis;
        double delayMillis;
    };

    void onGroups(const Group &a, const Group &b) {
        const double sentDelta = static_cast<double>(b.lastSent - a.lastSent) / 1000.0;
        const double arrivedDelta = static_cast<double>(b.lastArrived - a.lastArrived) / 1000.0;
        if (arrivedDelta < 0) return;
        if (sentDelta > 1000 || arrivedDelta > 3000) {  // 画面长时间静止或断过：之前的趋势没有意义
            reset();
            return;
        }
        deltas_ = std::min(deltas_ + 1, 1000);
        accumulated_ += arrivedDelta - sentDelta;
        smoothed_ = kSmoothing * smoothed_ + (1 - kSmoothing) * accumulated_;
        samples_.push_back({static_cast<double>(b.lastArrived) / 1000.0, smoothed_});
        if (samples_.size() > kWindow) samples_.pop_front();
        const double trend = samples_.size() == kWindow ? slope() : 0;
        detect(trend, sentDelta, static_cast<double>(b.lastArrived) / 1000.0);
    }

    double slope() const {
        double meanX = 0;
        double meanY = 0;
        for (const Sample &sample : samples_) {
            meanX += sample.arrivalMillis;
            meanY += sample.delayMillis;
        }
        meanX /= static_cast<double>(samples_.size());
        meanY /= static_cast<double>(samples_.size());
        double numerator = 0;
        double denominator = 0;
        for (const Sample &sample : samples_) {
            numerator += (sample.arrivalMillis - meanX) * (sample.delayMillis - meanY);
            denominator += (sample.arrivalMillis - meanX) * (sample.arrivalMillis - meanX);
        }
        return denominator == 0 ? 0 : numerator / denominator;
    }

    void detect(double trend, double sentDelta, double nowMillis) {
        const double modified = std::min(deltas_, 60) * trend * kGain;
        if (modified > threshold_) {
            overusingMillis_ = overusingMillis_ < 0 ? sentDelta / 2 : overusingMillis_ + sentDelta;
            ++overusingCount_;
            if (overusingMillis_ > kOveruseMillis && overusingCount_ > 1 && trend >= previousTrend_) {
                overusingMillis_ = 0;
                overusingCount_ = 0;
                usage_ = Usage::Overuse;
            }
        } else {
            overusingMillis_ = -1;
            overusingCount_ = 0;
            usage_ = modified < -threshold_ ? Usage::Underuse : Usage::Normal;
        }
        previousTrend_ = trend;
        adaptThreshold(std::fabs(modified), nowMillis);
    }

    /** 阈值跟着抖动走：抖动大的链路不会一直误报，也不会被并行的 TCP 流饿死。 */
    void adaptThreshold(double magnitude, double nowMillis) {
        if (lastThresholdMillis_ < 0) lastThresholdMillis_ = nowMillis;
        const double elapsed = std::min(nowMillis - lastThresholdMillis_, 100.0);
        lastThresholdMillis_ = nowMillis;
        if (magnitude > threshold_ + 15) return;  // 突变（如漫游）不应把阈值抬高
        const double k = magnitude < threshold_ ? 0.039 : 0.0087;
        threshold_ = std::clamp(threshold_ + k * (magnitude - threshold_) * elapsed, 6.0, 600.0);
    }

    std::optional<Group> current_;
    std::optional<Group> previous_;
    std::deque<Sample> samples_;
    double accumulated_ = 0;
    double smoothed_ = 0;
    int deltas_ = 0;
    double threshold_ = 12.5;
    double lastThresholdMillis_ = -1;
    double overusingMillis_ = -1;
    int overusingCount_ = 0;
    double previousTrend_ = 0;
    Usage usage_ = Usage::Normal;
};

class BandwidthEstimator {
public:
    BandwidthEstimator(int startKbps, int maxKbps) : estimate_(startKbps), max_(maxKbps) {}

    /**
     * 链路确定或切换（局域网 / P2P / 中继）时重设起点与上限；已经有反馈时只改上限。[lan]：中间只有 Wi-Fi 或网线，没有更窄的
     * 宽带出口，探测与丢包可以按这个前提来解读。
     */
    void configure(int startKbps, int maxKbps, bool lan = false) {
        max_ = maxKbps;
        lan_ = lan;
        if (!active_) estimate_ = startKbps;
        clampEstimate();
    }

    void onFeedback(const std::vector<PacketResult> &results, int64_t now) {
        if (results.empty()) return;
        active_ = true;
        lastFeedback_ = now;
        int64_t newestSent = 0;
        std::optional<int64_t> fastest;
        for (const PacketResult &result : results) {
            newestSent = std::max(newestSent, result.sent);
            ++lossTotal_;
            if (!result.received) {
                ++lossCount_;
                continue;
            }
            arrivals_.push_back({result.arrived, result.sent, result.bytes});
            const int64_t oneWay = result.arrived - result.sent;  // 含两端时钟之差，只能与基线相减
            fastest = fastest ? std::min(*fastest, oneWay) : oneWay;
            if (result.probe != 0) {
                addProbe(result);
            } else {
                trend_.add(result);
            }
        }
        // 反馈最多攒 50 ms 才回，这样得到的往返偏大；取一段时间里的最小值接近真实往返，超出它的部分就是排队。
        rtts_.push_back({now, now - newestSent});
        while (rtts_.size() > 1 && now - rtts_.front().at > kRttWindowMicros) rtts_.pop_front();
        if (fastest) oneWays_.push_back({now, *fastest});
        while (oneWays_.size() > 1 && now - oneWays_.front().at > kRttWindowMicros) oneWays_.pop_front();
        updateLoss(now);
        applyProbe(now);
        applyDelay(now);
        drainStandingQueue(now);
        clampEstimate();
        lastUpdate_ = now;
    }

    /** 定期调用：在发却长时间收不到反馈，说明链路断了或反向也堵死，逐步降速。 */
    void onTick(int64_t now, bool sending) {
        if (!active_ || !sending) {
            lastSilence_ = now;
            return;
        }
        if (now - std::max(lastFeedback_, lastSilence_) < (stalled() ? kStalledSilenceMicros : kSilenceMicros)) return;
        lastSilence_ = now;
        decreaseTo(estimate_ * 0.7, now);
    }

    bool active() const { return active_; }
    int availableKbps() const { return static_cast<int>(estimate_); }
    double lossRate() const { return lossRate_; }

    int64_t rttMicros() const {
        int64_t best = 0;
        for (const Rtt &rtt : rtts_) best = best == 0 ? rtt.value : std::min(best, rtt.value);
        return best;
    }

    /** 最近一次测得的往返，含此刻的排队。 */
    int64_t lastRttMicros() const { return rtts_.empty() ? 0 : rtts_.back().value; }

    /** 路由器里正排着长队：此时发送节奏不能高于估计值，否则队列排不空。 */
    bool queueing() const { return !rtts_.empty() && rtts_.back().value >= rttMicros() + kStandingQueueMicros; }

    /** 最近一次因过载或丢包降速的时刻；没有为 0。 */
    int64_t lastDecrease() const { return lastDecrease_; }

    /**
     * 现在该不该探测、以多快的速率：起步时立即试 3 倍，成功就继续翻倍；之后隔一段时间试 2 倍，探不出更多就拉长间隔。
     * 返回 0 表示不探测。[now] 之后调用方应在返回非零时登记一个新的探测簇。
     */
    int wantProbe(int64_t now) {
        if (!active_ || estimate_ >= max_ * 0.95 || lossRate_ > (lan_ ? kLanProbeLoss : 0.02)) return 0;
        if (pendingProbe_ != 0) return 0;
        if (nextProbe_ == 0) return startProbe(3.0);
        // 降速后等队列排空再探；但不能每降一次就往后推，否则误判接连不断时永远没有机会纠正。
        if (now < nextProbe_ || (lastDecrease_ != 0 && now - lastDecrease_ < kProbeSettleMicros)) return 0;
        return startProbe(2.0);
    }

    int probeId() const { return probeId_; }

    /** 探测没能发出去（画面正忙、没有机会插入填充）：稍后再试。 */
    void cancelProbe(int64_t now) {
        pendingProbe_ = 0;
        nextProbe_ = now + 1000000;
    }

private:
    static constexpr double kMinKbps = 300;
    static constexpr double kMinProbeKbps = 1500;
    static constexpr int64_t kSilenceMicros = 500000;
    /** 链路刚停住过，再停半秒很平常：等久一点再当作断了。这段时间发送端受未确认数据量的限制，不会一直往里灌。 */
    static constexpr int64_t kStalledSilenceMicros = 1500000;
    static constexpr int64_t kRateWindowMicros = 500000;
    static constexpr int64_t kRttWindowMicros = 20000000;
    /** 最近这段时间里最快的包也慢了这么多，才算真的在排队。 */
    static constexpr int64_t kStandingWindowMicros = 150000;
    static constexpr int64_t kStandingDelayMicros = 15000;
    /** 比基线多出这么多往返、持续这么久，就是队列里一直有积压。 */
    static constexpr int64_t kStandingQueueMicros = 100000;
    static constexpr int64_t kStandingMicros = 200000;
    /** 包等了这么久才一起到，就是链路停住过；此后 1 秒内，要这 1 秒里最快的包都慢得多，才算真的在排队。 */
    static constexpr int64_t kStallMicros = 60000;
    static constexpr int64_t kStalledWindowMicros = 1000000;
    static constexpr int64_t kStalledDelayMicros = 50000;
    static constexpr double kStalledDecrease = 0.7;
    static constexpr int64_t kProbeAfterDecreaseMicros = 5000000;
    static constexpr int64_t kProbeSettleMicros = 1000000;
    static constexpr int64_t kProbeTimeoutMicros = 1000000;
    static constexpr int64_t kProbeRetryMicros = 1000000;
    /** 链路时停时走：多试几次，总有一次赶上它畅通的时候。一次探测只有几 KB。 */
    static constexpr int64_t kStalledProbeRetryMicros = 300000;
    /** 局域网里丢包多半是信号干扰而不是拥塞：丢包 2%–10% 时不增长，但允许探测，否则一直有丢包就再也升不回去。 */
    static constexpr double kLanProbeLoss = 0.10;
    static constexpr double kProbeTrusted = 0.8;
    static constexpr int64_t kProbeConfirmMicros = 2000000;
    static constexpr int64_t kProbeIntervalMicros = 4000000;
    static constexpr int64_t kMaxProbeIntervalMicros = 60000000;

    struct Arrival {
        int64_t at;
        int64_t sent;
        int bytes;
    };
    struct Rtt {
        int64_t at;
        int64_t value;
    };
    struct ProbeStats {
        int packets = 0;
        int64_t bytes = 0;
        int64_t firstSent = 0;
        int64_t lastSent = 0;
        int64_t firstArrived = 0;
        int64_t lastArrived = 0;
        int lastSentBytes = 0;
        int firstArrivedBytes = 0;
        std::vector<int64_t> arrivals;
    };

    int startProbe(double factor) {
        pendingProbe_ = ++probeId_;
        // 估计很低时只试 2 倍，几个包就发完了，什么也测不出；1.5 Mbps 发 15 ms 不到 3 KB，再慢的链路也不受影响。
        probeRate_ = std::min(std::max(estimate_ * factor, kMinProbeKbps), max_ * 1.05);
        probeStats_ = ProbeStats{};
        probeStarted_ = 0;
        return static_cast<int>(probeRate_);
    }

    void addProbe(const PacketResult &result) {
        if (result.probe != pendingProbe_) return;
        ProbeStats &stats = probeStats_;
        if (stats.packets == 0 || result.sent < stats.firstSent) stats.firstSent = result.sent;
        if (stats.packets == 0 || result.sent >= stats.lastSent) {
            stats.lastSent = result.sent;
            stats.lastSentBytes = result.bytes;
        }
        if (stats.packets == 0 || result.arrived < stats.firstArrived) {
            stats.firstArrived = result.arrived;
            stats.firstArrivedBytes = result.bytes;
        }
        if (stats.packets == 0 || result.arrived > stats.lastArrived) stats.lastArrived = result.arrived;
        ++stats.packets;
        stats.bytes += result.bytes;
        stats.arrivals.push_back(result.arrived);
    }

    /** 反馈分几次到：最近一次没有再带来新的探测包时结算。 */
    void applyProbe(int64_t now) {
        if (pendingProbe_ == 0) return;
        if (probeStarted_ == 0) probeStarted_ = now;
        const bool settled = probeStats_.packets > 0 && probeStats_.packets == probeSettledPackets_;
        probeSettledPackets_ = probeStats_.packets;
        if (!settled && now - probeStarted_ < kProbeTimeoutMicros) return;
        const std::optional<double> result = measureProbe();
        const double target = probeRate_;
        pendingProbe_ = 0;
        probeSettledPackets_ = -1;
        // 包太少，或测得比正在用的速率还低得多（正好碰上 Wi-Fi 停顿）：什么也说明不了，不当作“摸到顶”，过一会儿再试。
        if (!result || *result < estimate_ * kProbeTrusted) {
            nextProbe_ = now + (stalled() ? kStalledProbeRetryMicros : kProbeRetryMicros);
            return;
        }
        const double measured = *result;
        const bool improved = measured > estimate_ * 1.05;
        if (improved) {
            estimate_ = measured;
            trend_.reset();
            probeInterval_ = kProbeIntervalMicros;
        }
        // 达到了探测速率的七成以上：可能还有余量，马上接着翻倍；否则多半摸到了顶，也可能只是碰上抖动，过一会儿确认一次。
        nextProbe_ = now + (!improved ? probeInterval_ : measured > target * 0.7 ? 0 : kProbeConfirmMicros);
        if (!improved) probeInterval_ = std::min(probeInterval_ * 2, kMaxProbeIntervalMicros);
    }

    /** 一次探测十几毫秒，中间隔了这么久才接着到，是链路停住了，不是它只能跑这么慢。 */
    static int64_t stalledMicros(std::vector<int64_t> arrivals) {
        std::sort(arrivals.begin(), arrivals.end());
        int64_t total = 0;
        for (size_t i = 1; i < arrivals.size(); ++i) {
            const int64_t gap = arrivals[i] - arrivals[i - 1];
            if (gap >= kStallMicros) total += gap;
        }
        return total;
    }

    std::optional<double> measureProbe() const {
        const ProbeStats &stats = probeStats_;
        if (stats.packets < 5) return std::nullopt;
        const int64_t sentMicros = stats.lastSent - stats.firstSent;
        const int64_t arrivedMicros = stats.lastArrived - stats.firstArrived - (lan_ ? stalledMicros(stats.arrivals) : 0);
        if (sentMicros < 1000) return std::nullopt;
        // 首尾各少算一个包：n 个包之间只有 n−1 个间隔。1 字节/µs = 8 Mbps。
        const double sentKbps = static_cast<double>(stats.bytes - stats.lastSentBytes) * 8000.0 / static_cast<double>(sentMicros);
        double arrivedKbps = arrivedMicros < 1000 ? sentKbps * 3 : static_cast<double>(stats.bytes - stats.firstArrivedBytes) * 8000.0 /
                                                                      static_cast<double>(arrivedMicros);
        // 挤成一团到达（停顿之后一起放出来，或接收端成批读包）时间隔没有意义。局域网里说明链路一恢复就全送到了，至少跟得上探测的
        // 速率；万一高了，后面的延迟会把它降下来。经过宽带时，包也可能是在更窄的出口排完队才被 Wi-Fi 攒到一起的，只能改算从
        // 第一个包发出到全部送达（扣掉传播延迟）的平均速率，停顿也算在内，只会偏低。
        if (arrivedKbps > sentKbps * 2 && !lan_) {
            const int64_t delivery = std::max(sentMicros, stats.lastArrived - stats.firstSent - baseOneWay());
            arrivedKbps = static_cast<double>(stats.bytes) * 8000.0 / static_cast<double>(delivery);
        }
        // 到达明显慢于发送：探测已超过瓶颈，到达速率就是带宽，留一点余量。
        return arrivedKbps < sentKbps * 0.9 ? arrivedKbps * 0.95 : std::min(sentKbps, arrivedKbps);
    }

    void updateLoss(int64_t now) {
        if (lossTotal_ < 20 || now - lossSince_ < 200000) return;
        const double rate = static_cast<double>(lossCount_) / static_cast<double>(lossTotal_);
        lossRate_ = lossRate_ * 0.5 + rate * 0.5;
        lossTotal_ = 0;
        lossCount_ = 0;
        lossSince_ = now;
        if (rate <= 0.10 || lossRate_ <= 0.05 || now - lastDecrease_ < responseMicros()) return;
        // 报告里的丢包发生在一个往返加排队时间之前，降速后还会陆续收到旧的：以实际到达的速率兜底，不要越降越低。
        const std::optional<double> bottleneck = bottleneckKbps();
        const double reduced = estimate_ * (1 - 0.5 * rate);
        decreaseTo(bottleneck ? std::max(reduced, *bottleneck * 0.85) : reduced, now);
    }

    /**
     * 降到 [target]，返回是否真的降了。已经在最低值时不算：否则在延迟一直偏高的网络上会不停地“再降一次”，把探测无限推迟，
     * 困在谷底。
     */
    bool decreaseTo(double target, int64_t now) {
        target = std::max(target, kMinKbps);
        if (target >= estimate_) return false;
        estimate_ = target;
        onDecrease(now);
        return true;
    }

    /** 降速可能是误判，也可能只是短暂的：探测恢复到最短间隔，尽快确认能不能升回去。 */
    void onDecrease(int64_t now) {
        lastDecrease_ = now;
        probeInterval_ = kProbeIntervalMicros;
        if (nextProbe_ != 0) nextProbe_ = std::min(nextProbe_, now + kProbeAfterDecreaseMicros);
    }

    int64_t baseOneWay() const {
        int64_t best = oneWays_.front().value;
        for (const Rtt &entry : oneWays_) best = std::min(best, entry.value);
        return best;
    }

    /**
     * 最近一小段时间里最快的包比基线慢多少：真的排起队时，每个包都要等；Wi-Fi 抖动时总有几个包很快。停顿有几百毫秒长，
     * 要看完整的 1 秒才等得到它畅通的时候。
     * 到达的包太少、或集中在一瞬间（停顿之后一起放出来）时看不出来，返回空。
     */
    std::optional<int64_t> standingDelay() const {
        if (arrivals_.empty() || oneWays_.empty()) return std::nullopt;
        const int64_t window = stalled() ? kStalledWindowMicros : kStandingWindowMicros;
        const int64_t newest = arrivals_.back().at;
        int64_t oldest = newest;
        int64_t fastest = arrivals_.back().at - arrivals_.back().sent;
        int count = 0;
        for (auto it = arrivals_.rbegin(); it != arrivals_.rend() && newest - it->at <= window; ++it) {
            oldest = std::min(oldest, it->at);
            fastest = std::min(fastest, it->at - it->sent);
            ++count;
        }
        if (count < 3 || newest - oldest < window / 2) return std::nullopt;
        return fastest - baseOneWay();
    }

    size_t rateWindowStart() const {
        size_t first = arrivals_.size() - 1;
        while (first > 0 && arrivals_.back().at - arrivals_[first - 1].at <= kRateWindowMicros) --first;
        return first;
    }

    std::optional<double> ackedKbps() {
        if (arrivals_.empty()) return std::nullopt;
        const int64_t newest = arrivals_.back().at;
        while (newest - arrivals_.front().at > kStalledWindowMicros) arrivals_.pop_front();
        const size_t first = rateWindowStart();
        const int64_t span = newest - arrivals_[first].at;
        if (span < kRateWindowMicros * 3 / 5 || arrivals_.size() - first < 10) return std::nullopt;
        int64_t bytes = 0;
        for (size_t i = first; i < arrivals_.size(); ++i) bytes += arrivals_[i].bytes;
        return static_cast<double>(bytes) * 8000.0 / static_cast<double>(span);
    }

    /**
     * 过载时瓶颈实际放行的速率：只算我们自己发得不比估计值慢的那些间隔。发送端停下来或本来就发得慢时（帧与帧之间、丢了排队的帧），
     * 到达也必然慢，算进去会把“我们发得少”当成“链路窄”，越降越低。
     */
    std::optional<double> bottleneckKbps() {
        const std::optional<double> acked = ackedKbps();
        int64_t bytes = 0;
        int64_t micros = 0;
        const size_t first = arrivals_.empty() ? 0 : rateWindowStart();
        int64_t batch = arrivals_.empty() ? 0 : arrivals_[first].bytes;  // 发送端一次醒来发出的一批，时刻相同
        for (size_t i = first + 1; i < arrivals_.size(); ++i) {
            const int64_t sentDelta = arrivals_[i].sent - arrivals_[i - 1].sent;
            const bool continuous = sentDelta >= 0 && static_cast<double>(sentDelta) * estimate_ <= static_cast<double>(batch) * 8000.0;
            batch = sentDelta == 0 ? batch + arrivals_[i].bytes : arrivals_[i].bytes;
            if (!continuous) continue;
            bytes += arrivals_[i].bytes;
            micros += arrivals_[i].at - arrivals_[i - 1].at;
        }
        if (micros < 20000 || bytes < 10000) return acked;
        const double rate = static_cast<double>(bytes) * 8000.0 / static_cast<double>(micros);
        return acked ? std::max(*acked, rate) : rate;
    }

    /** 两次降速之间至少隔这么久，让上一次的效果先反映回来；用最近的往返（含排队），而不是最小值。 */
    int64_t responseMicros() const {
        return std::clamp<int64_t>(rtts_.empty() ? 0 : rtts_.back().value, 10000, 500000) + 100000;
    }

    /**
     * 因延迟降速。Wi-Fi 整个停住时，那段时间的到达速率什么也说明不了，不能当成瓶颈带宽，一次最多降三成；真的变窄了后面还会
     * 接着降（发送端限制了未确认的数据量，这段时间不会越积越多）。
     */
    bool backOff(double target, int64_t now) {
        return decreaseTo(stalled() ? std::max(target, estimate_ * kStalledDecrease) : target, now);
    }

    /** 最近的到达里有过明显的停顿：包早就发出来了，却隔了很久才一起到。 */
    bool stalled() const {
        for (size_t i = arrivals_.size(); i-- > 1;) {
            if (arrivals_.back().at - arrivals_[i].at > kStalledWindowMicros) break;
            const int64_t gap = arrivals_[i].at - arrivals_[i - 1].at;
            if (gap >= kStallMicros && arrivals_[i].at - arrivals_[i].sent - baseOneWay() >= gap / 2) return true;
        }
        return false;
    }

    void applyDelay(int64_t now) {
        const std::optional<double> acked = ackedKbps();
        switch (trend_.usage()) {
            case TrendlineDetector::Usage::Overuse: {
                if (lastDecrease_ != 0 && now - lastDecrease_ < responseMicros()) return;
                if (standingDelay().value_or(0) < (stalled() ? kStalledDelayMicros : kStandingDelayMicros)) break;  // 只是抖动：当作正常
                // 过载时到达速率就是瓶颈带宽；还测不出来时先减半，不能继续往里灌。
                const std::optional<double> bottleneck = bottleneckKbps();
                const double target = bottleneck ? *bottleneck * 0.85 : estimate_ * 0.5;
                if (bottleneck) capacity_ = capacity_ == 0 ? *bottleneck : capacity_ * 0.7 + *bottleneck * 0.3;
                trend_.reset();
                // 到达得并不比估计值慢时 target 不低于估计值：误判，不当作降过速，免得推迟探测、收紧发送节奏。
                backOff(target, now);
                return;
            }
            case TrendlineDetector::Usage::Underuse:
                return;  // 正在排空队列：保持
            case TrendlineDetector::Usage::Normal:
                break;
        }
        if (!acked || lossRate_ > 0.02 || lastUpdate_ == 0) return;
        const double limit = *acked * 1.5 + 100;
        if (estimate_ >= limit) return;
        const double seconds = std::min(static_cast<double>(now - lastUpdate_) / 1e6, 1.0);
        if (capacity_ != 0 && estimate_ > capacity_ * 1.2) capacity_ = 0;  // 已明显超过上次的瓶颈：它变宽了
        const bool nearCapacity = capacity_ != 0 && estimate_ > capacity_ * 0.8;
        const double grown = nearCapacity ? estimate_ + std::max(100.0, estimate_ * 0.02) * seconds : estimate_ * std::pow(1.08, seconds);
        estimate_ = std::min(grown, limit);
    }

    /**
     * 常驻排队：路由器的队列塞满之后延迟不再增长，趋势线看不出过载；丢包又可能不到 10%。这时速率略高于瓶颈，
     * 延迟会一直居高不下。降到到达速率的七成，约一秒排空。
     */
    void drainStandingQueue(int64_t now) {
        if (!queueing()) {
            queuedSince_ = 0;
            return;
        }
        if (queuedSince_ == 0) queuedSince_ = now;
        if (now - queuedSince_ < kStandingMicros || now - drainedAt_ < rtts_.back().value + 500000) return;
        if (stalled() && standingDelay().value_or(0) < kStandingQueueMicros) return;  // 往返长是因为链路停住过，不是一直在排队
        const std::optional<double> bottleneck = bottleneckKbps();
        if (!bottleneck || !backOff(*bottleneck * 0.7, now)) return;
        drainedAt_ = now;
        trend_.reset();
    }

    void clampEstimate() { estimate_ = std::clamp(estimate_, kMinKbps, static_cast<double>(max_)); }

    double estimate_;
    int max_;
    bool lan_ = false;
    bool active_ = false;
    TrendlineDetector trend_;
    std::deque<Arrival> arrivals_;
    std::deque<Rtt> rtts_;
    std::deque<Rtt> oneWays_;  // 每次反馈里最快的单程
    double capacity_ = 0;  // 过载时测得的瓶颈带宽
    int64_t lastFeedback_ = 0;
    int64_t lastUpdate_ = 0;
    int64_t lastDecrease_ = 0;
    int64_t lastSilence_ = 0;
    int64_t queuedSince_ = 0;
    int64_t drainedAt_ = 0;

    int lossTotal_ = 0;
    int lossCount_ = 0;
    int64_t lossSince_ = 0;
    double lossRate_ = 0;

    int probeId_ = 0;
    int pendingProbe_ = 0;
    double probeRate_ = 0;
    ProbeStats probeStats_;
    int probeSettledPackets_ = -1;
    int64_t probeStarted_ = 0;
    int64_t nextProbe_ = 0;
    int64_t probeInterval_ = kProbeIntervalMicros;
};

}  // namespace gorc::cc
