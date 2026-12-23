#include "rtp/video_send_handler.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <thread>
#include <utility>
#include <vector>

#include "cc/bandwidth_estimator.hpp"
#include "rtp/twcc.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"

namespace gorc::rtp {
namespace {

constexpr const char *kTag = "cc";
constexpr size_t kStoredPackets = 1024;
// RTCP 负载特定反馈（RFC 4585、5104）。
constexpr uint8_t kRtcpPayloadFeedback = 206;
constexpr int kPliFormat = 1;
constexpr int kFirFormat = 4;
/** 每个包在线路上比 RTP 报文多出的字节：IPv4 + UDP 头 28，SRTP 认证标签 10～16。 */
constexpr int kOverheadBytes = 42;
constexpr int64_t kPaceIntervalMicros = 5000;
constexpr double kPaceFactor = 1.5;
constexpr double kLanPaceFactor = 4.0;
constexpr int kMinPaceKbps = 500;
/** 降速之后这段时间局域网也按 1.5 倍发，不再放开突发。 */
constexpr int64_t kLanCautionMicros = 2000000;
/** 已发出、对端还没确认的数据最多是一个往返加这么久的量，且后一部分不超过 kMaxUnconfirmedBytes；见 windowFull。 */
constexpr int64_t kUnconfirmedMicros = 250000;
constexpr double kMaxUnconfirmedBytes = 800000;
constexpr int64_t kMaxBacklogMicros = 400000;
/** 关键帧发了多久，它后面的帧就允许积压多久，最多这么久；见 trimBacklog。 */
constexpr int64_t kMaxKeyframeBacklogMicros = 3000000;
constexpr int64_t kMaxRepairMicros = 200000;
constexpr int64_t kKeyframeRequestMicros = 500000;
constexpr int64_t kMaxRetransmitAgeMicros = 600000;
constexpr int64_t kProbeMicros = 15000;
/** 探测至少发这么多包才算数：速率很低时 15 ms 只够发一两个，测不出到达速率。最长不超过 kMaxProbeMicros。 */
constexpr int kMinProbePackets = 8;
constexpr int64_t kMaxProbeMicros = 80000;
constexpr int64_t kProbeWaitMicros = 500000;
constexpr size_t kPaddingBytes = 224;
constexpr int64_t kHistoryMicros = 10000000;
constexpr size_t kMaxHistory = 6000;

uint8_t *bytesOf(rtc::message_ptr &message) { return reinterpret_cast<uint8_t *>(message->data()); }

void write16(uint8_t *target, uint16_t value) {
    target[0] = static_cast<uint8_t>(value >> 8);
    target[1] = static_cast<uint8_t>(value & 0xFF);
}

/** 这个包是不是关键帧的开头：我们的编码器在每个关键帧前都放 SPS。 */
bool startsKeyframe(const rtc::message_ptr &message) {
    const auto *data = reinterpret_cast<const uint8_t *>(message->data());
    const auto *header = reinterpret_cast<const rtc::RtpHeader *>(data);
    const size_t offset = header->getSize() + header->getExtensionHeaderSize(message->size());
    return offset < message->size() && (data[offset] & 0x1F) == video::kNalSps;
}

struct Sent {
    int64_t at = 0;
    int bytes = 0;
    int probe = 0;
    /** 重传的包：对端可能已经收到原包，重复的会被 SRTP 的防重放丢掉、报成没到，不能算作丢包。 */
    bool retransmission = false;
    bool reportedLost = false;
    int64_t total = 0;  // 发出这个包之后累计发送的字节
};

struct Stored {
    rtc::message_ptr message;
    size_t twccOffset = 0;
    int64_t sentAt = 0;    // 第一次发出的时刻
    int64_t resentAt = 0;  // 最近一次排入重传的时刻
};

/** 排队等发的媒体包；key 为所属的帧是不是关键帧。 */
struct Queued {
    rtc::message_ptr message;
    bool key = false;
};

struct Retransmission {
    rtc::message_ptr message;
    size_t twccOffset = 0;
};

}  // namespace

// 发送线程与处理器共同持有：处理器可能在发送线程自己的回调里被释放，线程退出前状态必须还在。
struct VideoSendHandler::State : std::enable_shared_from_this<VideoSendHandler::State> {
    State(std::optional<uint8_t> id, Callbacks functions) : twccId(id), callbacks(std::move(functions)) {}

    const std::optional<uint8_t> twccId;
    const Callbacks callbacks;

    mutable std::mutex mutex;
    std::condition_variable wake;
    bool stopped = false;
    rtc::message_callback send;

    std::deque<Queued> queue;
    size_t queuedBytes = 0;  // 不含关键帧，见 trimBacklog
    std::deque<Retransmission> retransmissions;
    bool lastWasRetransmission = false;
    std::array<Stored, kStoredPackets> stored;
    std::optional<uint16_t> nextSequence;
    int64_t nextTransport = int64_t{1} << 32;
    std::map<int64_t, Sent> history;
    int64_t sentBytes = 0;       // 累计发送
    int64_t confirmedBytes = 0;  // 反馈报告到的最新一个包为止的累计发送，不论到没到
    bool dropUntilKeyframe = false;
    int64_t lastKeyframeRequest = 0;
    bool sendingKeyframe = false;      // 正在发的那一帧是关键帧
    int64_t keyframeStartedAt = 0;     // 最近一个关键帧开始发的时刻
    int64_t keyframeSentAt = 0;        // 最近一个关键帧发完的时刻
    int64_t backlogAllowance = 0;      // 关键帧刚发完、后面的帧还没追上时的积压上限；追上后为 0
    std::optional<uint16_t> keyframeSequence;  // 最近一个关键帧的第一个包

    // 最近发出的媒体包：填充包沿用它的 SSRC、负载类型与时间戳，且只能插在一帧结束之后。
    std::optional<uint32_t> lastTimestamp;
    uint32_t lastSsrc = 0;
    uint8_t lastPayloadType = 0;
    bool atFrameBoundary = false;

    cc::BandwidthEstimator estimator{6000, 45000};
    bool lan = false;
    int targetKbps = 6000;
    double budget = 0;  // 字节；可以欠一个包
    int64_t lastRun = 0;
    bool idle = true;  // 上一轮没有要发的，睡到有新帧才醒
    int probeKbps = 0;
    int64_t probeSince = 0;   // 想探测的时刻
    int64_t probeUntil = 0;   // 已开始时的结束时刻
    int probePackets = 0;     // 这次探测已发的包数
    int loggedKbps = 0;

    std::thread thread;

    int paceKbps(int64_t now) const {
        if (probeUntil != 0) return probeKbps;
        const bool calm = estimator.lastDecrease() == 0 || now - estimator.lastDecrease() > kLanCautionMicros;
        const double factor = estimator.queueing() ? 1.0 : lan && calm ? kLanPaceFactor : kPaceFactor;
        const int base = estimator.active() ? estimator.availableKbps() : targetKbps;
        return std::max(kMinPaceKbps, static_cast<int>(base * factor));
    }

    /**
     * 发出去还没确认的太多：Wi-Fi 会整个停住几百毫秒，照发不误只会灌满系统的发送缓冲区（Android 约 1.1 MB），之后的包在本机就被丢掉，
     * 恢复后还要先送完一缓冲区的旧画面。停下来等，包留在自己的队列里，随时可以按积压处理。
     * 期间仍以最低速率发：如果最后几个包恰好丢了，对端没有新包可报告，完全停住就再也等不到反馈。
     * 探测不受限制：估计很低时上限只有几 KB，时停时走的 Wi-Fi 上几乎一直是满的，探测被压成最低速率就永远测不出更多带宽。
     * 一次探测只相当于 30 ms 的量，没有结果之前也不会再发下一次。
     */
    bool windowFull() const {
        if (!twccId || !estimator.active() || probeUntil != 0) return false;
        const double bytesPerMicro = estimator.availableKbps() / 8000.0;
        const double limit = bytesPerMicro * static_cast<double>(estimator.rttMicros()) +
                             std::min(bytesPerMicro * static_cast<double>(kUnconfirmedMicros), kMaxUnconfirmedBytes);
        return static_cast<double>(sentBytes - confirmedBytes) > limit;
    }

    void enqueue(rtc::message_vector &messages) {
        std::vector<rtc::message_ptr> packets;
        for (auto &message : messages) {
            if (message && message->type != rtc::Message::Control && message->size() >= sizeof(rtc::RtpHeader)) packets.push_back(std::move(message));
        }
        messages.erase(std::remove(messages.begin(), messages.end(), nullptr), messages.end());
        if (packets.empty()) return;
        const bool key = startsKeyframe(packets.front());
        if (dropUntilKeyframe && !key) return;
        dropUntilKeyframe = false;
        // 新的关键帧不依赖之前的画面：排在它前面、还没开始发的都已作废（包括更早的关键帧），不清掉就会越积越多。
        // 已发出但丢了的包同理不必再重传：对端会直接跳到这个关键帧。
        if (key) {
            dropQueue();
            retransmissions.clear();
        }
        for (auto &packet : packets) {
            if (!key) queuedBytes += packet->size() + kOverheadBytes;
            queue.push_back(Queued{std::move(packet), key});
        }
    }

    /**
     * 丢掉所有排队的包，包括发到一半的那一帧：接下来一定是关键帧，不依赖它们。对端看到时间戳变了而前一帧没有结尾，
     * 会当成残帧丢掉，从关键帧接上；硬把作废的大帧发完，在慢速链路上要多停半秒。
     */
    void dropQueue() {
        queue.clear();
        queuedBytes = 0;
        sendingKeyframe = false;
    }

    bool keyframePending() const {
        return sendingKeyframe || std::any_of(queue.begin(), queue.end(), [](const Queued &entry) { return entry.key; });
    }

    /**
     * 对端要关键帧（PLI/FIR）时该不该理：上一个还在发，或刚发完、对端还没来得及收到并回应，就不再出新的——
     * 新关键帧会让还没发完的那个作废，慢速链路上反复请求会导致哪个都发不完。对端没收到会每 300 ms 再要。
     */
    bool acceptKeyframeRequest(int64_t now) const {
        return !keyframePending() && (keyframeSentAt == 0 || now - keyframeSentAt > estimator.rttMicros() + 100000);
    }

    /**
     * 排队的普通帧按当前节奏要发多久；超过上限就丢掉还没开始发的，返回 true 表示需要关键帧。
     *
     * 关键帧不算、也不丢：慢速链路上一个复杂画面的关键帧自己就可能要发半秒以上，丢了再要一个只会一样大，永远没有画面。
     */
    bool trimBacklog(int64_t now) {
        if (dropUntilKeyframe) {
            // 请求过的关键帧迟迟没来（编码器正在重建等）：隔一段时间再要。
            if (now - lastKeyframeRequest < kKeyframeRequestMicros) return false;
            lastKeyframeRequest = now;
            return true;
        }
        // 关键帧还没发完时先不清理：清掉它后面的帧就得再要一个关键帧，慢速链路上会没完没了。
        if (keyframePending()) return false;
        const int pace = std::max(1, paceKbps(now));
        // 一次断崖丢了几百个包：全部补发要占住链路很久，对端也早过了截止时间，不如直接发一个关键帧。
        size_t repairBytes = 0;
        for (const Retransmission &entry : retransmissions) repairBytes += entry.message->size() + kOverheadBytes;
        if (static_cast<int64_t>(repairBytes) * 8000 / pace > kMaxRepairMicros) {
            log::info(kTag, "待补发的包有 " + std::to_string(retransmissions.size()) + " 个，改为发送关键帧");
            retransmissions.clear();
            dropQueue();
            dropUntilKeyframe = true;
            lastKeyframeRequest = now;
            return true;
        }
        const int64_t backlog = static_cast<int64_t>(queuedBytes) * 8000 / pace;
        if (backlog < kMaxBacklogMicros / 2) backlogAllowance = 0;
        // 慢速链路上一个关键帧要发半秒以上，这期间编出来的帧都排在后面。发送节奏比编码产出快，它们自己追得上；
        // 这时丢掉就得再要一个同样大的关键帧，于是没完没了，每秒只剩一两帧画面。
        if (backlog <= std::max(kMaxBacklogMicros, backlogAllowance)) return false;
        backlogAllowance = 0;
        dropQueue();
        dropUntilKeyframe = true;
        lastKeyframeRequest = now;
        log::info(kTag, "带宽不足，积压约 " + std::to_string(backlog / 1000) + " ms，丢弃排队的帧");
        return true;
    }

    /** 取一个该发的包并定下序号；没有可发的返回空。 */
    rtc::message_ptr take(int64_t now) {
        rtc::message_ptr message;
        size_t twccOffset = 0;
        bool media = false;
        bool key = false;
        // 有画面在等时与重传交替：一次丢几百个包的时候，重传不能把本来就不够的带宽独占了。
        const bool yield = lastWasRetransmission && !queue.empty();
        lastWasRetransmission = !retransmissions.empty() && !yield;
        if (lastWasRetransmission) {
            Retransmission next = std::move(retransmissions.front());
            retransmissions.pop_front();
            message = rtc::make_message(next.message->begin(), next.message->end());
            twccOffset = next.twccOffset;
        } else if (!queue.empty()) {
            key = queue.front().key;
            message = std::move(queue.front().message);
            queue.pop_front();
            if (!key) queuedBytes -= std::min(queuedBytes, message->size() + kOverheadBytes);
            media = true;
        } else if (probeUntil != 0 && atFrameBoundary && lastTimestamp) {
            message = makePadding();
            media = true;
        } else {
            return nullptr;
        }
        if (media) {
            if (!nextSequence) nextSequence = reinterpret_cast<const rtc::RtpHeader *>(message->data())->seqNumber();
            if (twccId) {
                std::vector<uint8_t> tagged = withTwccExtension(bytesOf(message), message->size(), *twccId, twccOffset);
                if (!tagged.empty()) {
                    const auto *data = reinterpret_cast<const std::byte *>(tagged.data());
                    message = rtc::make_message(data, data + tagged.size());
                }
            }
            auto *header = reinterpret_cast<rtc::RtpHeader *>(message->data());
            header->setSeqNumber(*nextSequence);
            stored[*nextSequence % kStoredPackets] = Stored{message, twccOffset, now, 0};
            if (key && header->timestamp() != lastTimestamp) {
                keyframeSequence = *nextSequence;
                keyframeStartedAt = now;
            }
            lastTimestamp = header->timestamp();
            lastSsrc = header->ssrc();
            lastPayloadType = header->payloadType();
            if (!header->padding()) {
                atFrameBoundary = header->marker() != 0;
                sendingKeyframe = key && !atFrameBoundary;
                if (key && atFrameBoundary) {
                    keyframeSentAt = now;
                    backlogAllowance = std::min(now - keyframeStartedAt, kMaxKeyframeBacklogMicros);
                }
            }
            ++*nextSequence;
        }
        const int wireBytes = static_cast<int>(message->size()) + kOverheadBytes;
        if (twccId && twccOffset != 0) {
            // 保存的那份与要发的是同一块内存：传输序号每次发送都不同，写之前先复制。
            if (media) message = rtc::make_message(message->begin(), message->end());
            write16(bytesOf(message) + twccOffset, static_cast<uint16_t>(nextTransport));
            if (probeUntil != 0) ++probePackets;
            sentBytes += wireBytes;
            history[nextTransport] = Sent{now, wireBytes, probeUntil != 0 ? estimator.probeId() : 0, !media, false, sentBytes};
            ++nextTransport;
            while (history.size() > kMaxHistory || (!history.empty() && now - history.begin()->second.at > kHistoryMicros)) {
                history.erase(history.begin());
            }
        }
        budget -= wireBytes;
        return message;
    }

    /** 只有填充的包：序号连续、时间戳沿用上一帧，对端按规范忽略内容，只用来占带宽。 */
    rtc::message_ptr makePadding() const {
        auto message = rtc::make_message(sizeof(rtc::RtpHeader) + kPaddingBytes);
        std::fill(message->begin(), message->end(), std::byte{0});
        auto *header = reinterpret_cast<rtc::RtpHeader *>(message->data());
        header->preparePacket();
        header->setPayloadType(lastPayloadType);
        header->setTimestamp(*lastTimestamp);
        header->setSsrc(lastSsrc);
        header->_first |= 0x20;
        message->back() = static_cast<std::byte>(kPaddingBytes);
        return message;
    }

    void updateProbe(int64_t now) {
        if (probeUntil != 0) {
            const bool enough = probePackets >= kMinProbePackets || now >= probeUntil - kProbeMicros + kMaxProbeMicros;
            if (now >= probeUntil && enough) {
                probeUntil = 0;
                probeKbps = 0;
                budget = 0;
            }
            return;
        }
        if (probeKbps == 0) {
            if (!twccId) return;
            probeKbps = estimator.wantProbe(now);
            probeSince = now;
        }
        if (probeKbps == 0) return;
        // 有积压时排队的画面就是现成的探测数据；没有时要等一帧发完，填充包只能插在两帧之间。
        if (lastTimestamp && (atFrameBoundary || !queue.empty())) {
            probeUntil = now + kProbeMicros;
            probePackets = 0;
            budget = 0;
            lastRun = now;  // 之前空闲的时间不能折成额度，否则探测变成一次突发，测不出速率
        } else if (now - probeSince > kProbeWaitMicros) {
            estimator.cancelProbe(now);
            probeKbps = 0;
        }
    }

    void run() {
        const std::shared_ptr<State> self = shared_from_this();
        std::unique_lock<std::mutex> lock(mutex);
        while (!stopped) {
            const int64_t now = clock::nowMicros();
            updateProbe(now);
            const bool needKeyframe = trimBacklog(now);
            // 空闲的时间不折成额度，只给一个节拍：否则每一帧都攒着上一帧之后的空档，一口气发完，等于没有匀速。
            const int64_t elapsed = lastRun == 0 ? 0 : std::min<int64_t>(now - lastRun, idle ? kPaceIntervalMicros : 100000);
            lastRun = now;
            const bool waiting = windowFull();
            const double bytesPerMicro = (waiting ? kMinPaceKbps : paceKbps(now)) / 8000.0;
            // 上限按实际睡了多久放宽：Windows 的定时精度可能有十几毫秒，不能因此发不满。
            const double limit = bytesPerMicro * static_cast<double>(std::max(kPaceIntervalMicros, elapsed));
            budget = std::min(budget + bytesPerMicro * static_cast<double>(elapsed), limit);
            std::vector<rtc::message_ptr> batch;
            while (budget > 0) {
                rtc::message_ptr message = take(now);
                if (!message) break;
                batch.push_back(std::move(message));
                if (!waiting && windowFull()) {
                    budget = std::min(budget, 0.0);
                    break;
                }
            }
            estimator.onTick(now, !queue.empty());
            const bool blocked = !queue.empty() || !retransmissions.empty() || probeUntil != 0;
            const rtc::message_callback sender = send;
            lock.unlock();
            // 发送不持锁：传输层有自己的锁，而它的接收线程会带着反馈进到这里。只有本线程发送，顺序不会乱。
            for (rtc::message_ptr &message : batch) {
                try {
                    sender(std::move(message));
                } catch (const std::exception &) {
                    break;  // 轨道已关闭，或重传的包太旧被 SRTP 拒绝：丢掉即可
                }
            }
            if (needKeyframe && callbacks.requestKeyframe) callbacks.requestKeyframe();
            batch.clear();
            lock.lock();
            if (stopped) break;
            idle = !blocked;
            if (blocked) {
                const double owed = std::max(0.0, -budget) / std::max(0.001, bytesPerMicro);
                const auto wait = std::clamp<int64_t>(static_cast<int64_t>(owed), 500, kPaceIntervalMicros);
                wake.wait_for(lock, std::chrono::microseconds(wait), [this] { return stopped; });
            } else {
                // 没有要发的：等新帧；定期醒来看是否该探测、反馈是否中断。
                wake.wait_for(lock, std::chrono::milliseconds(50),
                              [this] { return stopped || !queue.empty() || !retransmissions.empty(); });
            }
        }
    }

    void onNack(const uint8_t *data, size_t size, int64_t now) {
        // 对端没等到就会再请求：一个往返之内的重复请求，上一次的重传多半还在路上（或还排着队）。
        const int64_t patience = std::clamp<int64_t>(estimator.lastRttMicros() * 3 / 4, 20000, 400000);
        for (size_t offset = 12; offset + 4 <= size; offset += 4) {
            const auto first = static_cast<uint16_t>((data[offset] << 8) | data[offset + 1]);
            const auto mask = static_cast<uint16_t>((data[offset + 2] << 8) | data[offset + 3]);
            for (int bit = -1; bit < 16; ++bit) {
                if (bit >= 0 && ((mask >> bit) & 1) == 0) continue;
                const auto sequence = static_cast<uint16_t>(first + bit + 1);
                Stored &entry = stored[sequence % kStoredPackets];
                if (!entry.message || reinterpret_cast<const rtc::RtpHeader *>(entry.message->data())->seqNumber() != sequence) continue;
                // 早于最近一个关键帧的包不用补：对端收齐关键帧就直接从它接上。
                if (keyframeSequence && static_cast<int16_t>(static_cast<uint16_t>(sequence - *keyframeSequence)) < 0) continue;
                if (entry.resentAt != 0 && now - entry.resentAt < patience) continue;
                // 对端最多等 500 ms（FrameAssembler 的截止时间上限）：更早的补上也没用，只会占住本来就不够的带宽。
                if (now - entry.sentAt > kMaxRetransmitAgeMicros) continue;
                if (retransmissions.size() >= kStoredPackets) return;
                entry.resentAt = now;
                retransmissions.push_back(Retransmission{entry.message, entry.twccOffset});
            }
        }
    }

    /** 返回估计降到的值（没有明显下降为 0）。 */
    int onTransportFeedback(const uint8_t *data, size_t size, int64_t now) {
        const std::optional<TwccFeedback> feedback = decodeTwcc(data, size);
        if (!feedback) return 0;
        // 以已发出的最大传输序号为基准展开。
        const auto delta = static_cast<int16_t>(static_cast<uint16_t>(feedback->baseSequence - static_cast<uint16_t>(nextTransport)));
        const int64_t base = nextTransport + delta;
        std::vector<cc::PacketResult> results;
        for (size_t i = 0; i < feedback->arrivals.size(); ++i) {
            const auto it = history.find(base + static_cast<int64_t>(i));
            if (it == history.end()) continue;
            confirmedBytes = std::max(confirmedBytes, it->second.total);
            cc::PacketResult result;
            result.sent = it->second.at;
            result.bytes = it->second.bytes;
            result.probe = it->second.probe;
            if (feedback->arrivals[i]) {
                result.received = true;
                result.arrived = *feedback->arrivals[i];
                history.erase(it);
            } else {
                if (it->second.reportedLost || it->second.retransmission) continue;
                it->second.reportedLost = true;
            }
            results.push_back(result);
        }
        const int before = estimator.availableKbps();
        estimator.onFeedback(results, now);
        const int after = estimator.availableKbps();
        if (loggedKbps == 0 || after < loggedKbps * 0.7 || after > loggedKbps * 1.4) {
            loggedKbps = after;
            log::info(kTag, "可用带宽约 " + std::to_string(after) + " kbps（往返最短 " + std::to_string(estimator.rttMicros() / 1000) + " ms、此刻 " +
                                std::to_string(estimator.lastRttMicros() / 1000) + " ms，丢包 " +
                                std::to_string(static_cast<int>(estimator.lossRate() * 1000) / 10.0).substr(0, 4) + "%）");
        }
        return after < before ? after : 0;
    }
};

VideoSendHandler::VideoSendHandler(std::optional<uint8_t> twccId, Callbacks callbacks)
    : state_(std::make_shared<State>(twccId, std::move(callbacks))) {}

VideoSendHandler::~VideoSendHandler() { stop(); }

void VideoSendHandler::outgoing(rtc::message_vector &messages, const rtc::message_callback &send) {
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        if (state_->stopped) return;
        state_->send = send;
        state_->enqueue(messages);
        if (!state_->thread.joinable()) state_->thread = std::thread([state = state_] { state->run(); });
    }
    state_->wake.notify_one();
}

void VideoSendHandler::incoming(rtc::message_vector &messages, const rtc::message_callback &) {
    int decreased = 0;
    bool wake = false;
    bool keyframe = false;
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        const int64_t now = clock::nowMicros();
        for (const auto &message : messages) {
            if (!message || message->type != rtc::Message::Control) continue;
            const auto *data = reinterpret_cast<const uint8_t *>(message->data());
            // 一个 RTCP 复合包里依次排着几个报文。
            for (size_t offset = 0; offset + 4 <= message->size();) {
                const size_t length = (static_cast<size_t>((data[offset + 2] << 8) | data[offset + 3]) + 1) * 4;
                if (offset + length > message->size()) break;
                const int format = data[offset] & 0x1F;
                if (data[offset + 1] == kRtcpTransportFeedback && format == 1) {
                    state_->onNack(data + offset, length, now);
                    wake = !state_->retransmissions.empty();
                } else if (data[offset + 1] == kRtcpPayloadFeedback && (format == kPliFormat || format == kFirFormat)) {
                    keyframe = keyframe || state_->acceptKeyframeRequest(now);
                } else if (data[offset + 1] == kRtcpTransportFeedback && format == kTwccFormat && state_->twccId) {
                    const int after = state_->onTransportFeedback(data + offset, length, now);
                    if (after != 0) decreased = after;
                }
                offset += length;
            }
        }
    }
    if (wake) state_->wake.notify_one();
    if (decreased != 0 && state_->callbacks.onDecrease) state_->callbacks.onDecrease(decreased);
    if (keyframe && state_->callbacks.requestKeyframe) {
        log::debug(kTag, "收到关键帧请求（PLI/FIR）");
        state_->callbacks.requestKeyframe();
    }
}

void VideoSendHandler::setLink(bool lan, int startKbps, int maxKbps) {
    std::lock_guard<std::mutex> lock(state_->mutex);
    state_->lan = lan;
    state_->estimator.configure(startKbps, maxKbps, lan);
}

void VideoSendHandler::setTarget(int kbps) {
    std::lock_guard<std::mutex> lock(state_->mutex);
    state_->targetKbps = kbps;
}

VideoSendHandler::Network VideoSendHandler::network() const {
    std::lock_guard<std::mutex> lock(state_->mutex);
    Network result;
    result.valid = state_->estimator.active();
    result.availableKbps = state_->estimator.availableKbps();
    result.rttMs = static_cast<int>(state_->estimator.rttMicros() / 1000);
    result.lossRate = state_->estimator.lossRate();
    return result;
}

void VideoSendHandler::stop() {
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        state_->stopped = true;
        state_->queue.clear();
        state_->retransmissions.clear();
    }
    state_->wake.notify_all();
    if (!state_->thread.joinable()) return;
    if (state_->thread.get_id() == std::this_thread::get_id()) {
        state_->thread.detach();  // 在发送线程自己的回调里释放：线程随后看到 stopped 退出，状态由它持有
    } else {
        state_->thread.join();
    }
}

}  // namespace gorc::rtp
