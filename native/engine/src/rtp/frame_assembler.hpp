// H.264 接收端的排序、补包与组帧（docs/04 §6）。纯逻辑：不碰网络与时钟，时间由调用方传入，便于测试。
//
// - 按序号排好包，一帧的包到齐才交出去；先到的后续帧等着前面的补齐，解码顺序不乱，也不会把缺包的残帧送去解码。
// - 发现序号缺口立即请求重传（NACK），没补上就隔约 1.5 个往返再请求，之后间隔逐次翻倍；往返时间从“请求 → 重传到达”测得。
// - 等到截止时间仍补不齐就放弃：丢掉直到下一个关键帧之前的所有包（它们都依赖缺失的画面），并请求关键帧。
//   画面停在最后一个完整帧，不显示花屏。
// - 等多久、隔多久再请求，都不算链路整个没动静的时间（Wi-Fi 会停住几百毫秒）：重传的包就排在恢复后的头一批里，按墙上时钟算的话，
//   恢复后的第一个包就会触发“超时”，白白多要一个关键帧。
// - 不设抖动缓冲：没有缺口时包一到齐就交出，不增加延迟。
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <map>
#include <optional>
#include <vector>

#include "video/annexb.hpp"

namespace gorc::rtp {

struct AssembledFrame {
    std::vector<std::byte> data;  // Annex-B，起始码 00 00 00 01
    uint32_t timestamp = 0;
    uint8_t payloadType = 0;
};

class FrameAssembler {
public:
    /** 一次调用的结果：按解码顺序的完整帧、要请求重传的序号、是否要请求关键帧。 */
    struct Output {
        std::vector<AssembledFrame> frames;
        std::vector<uint16_t> nacks;
        bool requestKeyframe = false;
    };

    struct Stats {
        uint64_t requested = 0;  // 请求过重传的包（同一个包只算一次）
        uint64_t recovered = 0;  // 请求之后补上的包
        uint64_t abandoned = 0;  // 放弃等待、改要关键帧的次数
    };

    /** 收到一个 RTP 包（含头部，已解密）。格式不对的忽略。 */
    void insert(const uint8_t *data, size_t size, int64_t now, Output &out) {
        std::optional<Packet> packet = parse(data, size);
        if (packet) {
            const int64_t active = activeMicros(now);
            packet->arrival = active;
            store(readU16(data + 2), std::move(*packet), active);
            advance(out);
        }
        poll(now, out);
    }

    /** 到时间的重传请求与放弃；收到任何包（包括 RTCP）时都应调用。 */
    void poll(int64_t now, Output &out) {
        if (!started_) return;
        const int64_t active = activeMicros(now);
        requestMissing(active, out);
        const int64_t deadline = deadlineMicros();
        if (synced_) {
            const bool expired = !missing_.empty() && active - missing_.begin()->second.since > deadline;
            if (expired || packets_.size() > kMaxPackets) {
                giveUp();
                advance(out);
            }
        } else {
            prune(active - deadline);
        }
        if (!synced_ && (lastKeyframeRequest_ == 0 || now - lastKeyframeRequest_ >= kKeyframeRequestMicros)) {
            lastKeyframeRequest_ = now;
            out.requestKeyframe = true;
        }
    }

    const Stats &stats() const { return stats_; }

private:
    static constexpr int64_t kKeyframeRequestMicros = 300000;
    static constexpr int64_t kInitialRttMicros = 30000;
    static constexpr int64_t kSilenceMarginMicros = 20000;
    static constexpr int64_t kMinRetryMicros = 8000;
    static constexpr int64_t kMaxRetryMicros = 150000;
    static constexpr int64_t kMinDeadlineMicros = 60000;
    static constexpr int64_t kMaxDeadlineMicros = 500000;
    /** 序号一次跳过这么多：中断太久，发送端的重传缓存里也没有了，直接从关键帧重来。 */
    static constexpr int64_t kMaxGap = 2000;
    static constexpr size_t kMaxPackets = 8192;
    static constexpr size_t kMaxNacksPerPoll = 256;

    /** 除 lastKeyframeRequest_ 外，下面的时刻都是 activeMicros。 */
    struct Packet {
        uint32_t timestamp = 0;
        uint8_t payloadType = 0;
        bool marker = false;
        int64_t arrival = 0;
        std::vector<uint8_t> payload;
    };

    struct Missing {
        int64_t since = 0;
        int64_t lastRequest = 0;
        int tries = 0;
    };

    /**
     * 扣掉链路没动静的时间之后的时刻。每次收到包时推进：离上一次超过两个多帧间隔的算没动静，只按一个帧间隔计——
     * 平常帧与帧之间的空档仍然算在内，否则帧率低时永远等不到截止时间。
     */
    int64_t activeMicros(int64_t now) {
        const int64_t silence = lastActivity_ == 0 ? 0 : now - lastActivity_;
        if (silence > interval_ * 2 + kSilenceMarginMicros) silent_ += silence - interval_;
        lastActivity_ = now;
        return now - silent_;
    }

    static uint16_t readU16(const uint8_t *p) { return static_cast<uint16_t>((p[0] << 8) | p[1]); }
    static uint32_t readU32(const uint8_t *p) {
        return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) | (static_cast<uint32_t>(p[2]) << 8) | p[3];
    }

    static std::optional<Packet> parse(const uint8_t *data, size_t size) {
        if (size < 12 || (data[0] >> 6) != 2) return std::nullopt;
        size_t offset = 12 + static_cast<size_t>(data[0] & 0x0F) * 4;
        if ((data[0] & 0x10) != 0) {
            if (offset + 4 > size) return std::nullopt;
            offset += 4 + static_cast<size_t>(readU16(data + offset + 2)) * 4;
        }
        size_t padding = 0;
        if ((data[0] & 0x20) != 0) padding = data[size - 1];
        if (offset + padding > size) return std::nullopt;
        Packet packet;
        packet.marker = (data[1] & 0x80) != 0;
        packet.payloadType = data[1] & 0x7F;
        packet.timestamp = readU32(data + 4);
        packet.payload.assign(data + offset, data + size - padding);
        return packet;
    }

    /** 16 位序号展开成不回绕的 64 位，以最近的最大序号为基准。 */
    int64_t unwrap(uint16_t sequence) const {
        const auto delta = static_cast<int16_t>(static_cast<uint16_t>(sequence - static_cast<uint16_t>(highest_)));
        return highest_ + delta;
    }

    void store(uint16_t sequence, Packet &&packet, int64_t now) {
        if (!started_) {
            started_ = true;
            // 从一个大数起步：开头的乱序包展开后也不会是负数。
            highest_ = (int64_t{1} << 32) + sequence;
            floor_ = highest_;
            trackInterval(packet.timestamp);
            packets_.emplace(highest_, std::move(packet));
            return;
        }
        const int64_t index = unwrap(sequence);
        if (index < floor_ || packets_.count(index) != 0) return;  // 已交出、已放弃或重复
        if (index > highest_) {
            if (index - highest_ > kMaxGap) {
                restartAt(index);
            } else {
                for (int64_t lost = highest_ + 1; lost < index; ++lost) missing_[lost] = Missing{now, 0, 0};
            }
            highest_ = index;
            trackInterval(packet.timestamp);
        } else {
            const auto it = missing_.find(index);
            if (it != missing_.end()) {
                if (it->second.tries > 0) ++stats_.recovered;
                // 只请求过一次的才知道是哪次请求带来的；乱序到达的包没请求过，不算。
                if (it->second.tries == 1) sampleRtt(now - it->second.lastRequest);
                missing_.erase(it);
            }
        }
        if (startsWithSps(packet.payload)) keyframe_ = std::max(keyframe_, index);
        packets_.emplace(index, std::move(packet));
    }

    void sampleRtt(int64_t sample) { rtt_ = std::max<int64_t>(1000, (rtt_ * 7 + sample) / 8); }

    void trackInterval(uint32_t timestamp) {
        if (lastTimestamp_) {
            const auto delta = static_cast<int32_t>(timestamp - *lastTimestamp_);
            if (delta <= 0) return;
            // 90 kHz；静止画面的帧间隔可长达 1 秒，不应让截止时间跟着变长。
            const int64_t micros = std::clamp<int64_t>(static_cast<int64_t>(delta) * 1000 / 90, 4000, 50000);
            interval_ = (interval_ * 7 + micros) / 8;
        }
        lastTimestamp_ = timestamp;
    }

    int64_t retryMicros() const { return std::clamp(rtt_ * 3 / 2, kMinRetryMicros, kMaxRetryMicros); }

    /** 两个帧间隔加上够重传两次的时间：放弃的代价是一个完整的关键帧加一个往返，多等一次重传通常更快。 */
    int64_t deadlineMicros() const {
        return std::clamp(interval_ * 2 + rtt_ * 5 / 2 + 20000, kMinDeadlineMicros, kMaxDeadlineMicros);
    }

    void requestMissing(int64_t now, Output &out) {
        const int64_t retry = retryMicros();
        for (auto &[index, entry] : missing_) {
            if (out.nacks.size() >= kMaxNacksPerPoll) break;
            // 每次翻倍：链路突然排起长队时往返会涨到十几倍，按原来的间隔一直催，重复的重传反而会把链路占满。
            if (entry.tries > 0 && now - entry.lastRequest < retry << std::min(entry.tries - 1, 4)) continue;
            if (entry.tries == 0) ++stats_.requested;
            entry.lastRequest = now;
            ++entry.tries;
            out.nacks.push_back(static_cast<uint16_t>(index));
        }
    }

    /** 交出所有已到齐、轮到解码的帧。 */
    void advance(Output &out) {
        while (synced_ || findKeyframe()) {
            skipPadding();
            const std::optional<int64_t> end = findFrameEnd();
            if (!end) {
                // 前面有缺口，但后面已经有完整的关键帧：它不依赖缺失的画面，直接从它接上，不必等到截止时间。
                if (!skipToCompleteKeyframe()) return;
                continue;
            }
            AssembledFrame frame;
            const bool valid = assemble(floor_, *end, frame);
            packets_.erase(packets_.begin(), packets_.upper_bound(*end));
            floor_ = *end + 1;
            scan_ = floor_;
            if (valid) {
                out.frames.push_back(std::move(frame));
            } else {
                synced_ = false;  // 负载不合规范：后面的帧依赖它，从关键帧重来
            }
        }
    }

    /** 两帧之间只有填充的包（带宽探测）：占着序号但没有内容，跳过。 */
    void skipPadding() {
        for (auto it = packets_.begin(); it != packets_.end() && it->first == floor_ && it->second.payload.empty();) {
            it = packets_.erase(it);
            ++floor_;
            scan_ = floor_;
        }
    }

    /** 从 floor_ 起连续的包里找这一帧的最后一个；中间有缺口返回空。scan_ 记住查到哪里，大帧不必每个包都从头查。 */
    std::optional<int64_t> findFrameEnd() {
        const auto first = packets_.find(floor_);
        if (first == packets_.end()) return std::nullopt;
        for (auto it = packets_.find(scan_); it != packets_.end() && it->first == scan_; ++it, ++scan_) {
            if (it->second.timestamp != first->second.timestamp) return scan_ - 1;  // 末尾标志没有置位的发送端
            if (it->second.marker) return scan_;
        }
        return std::nullopt;
    }

    bool skipToCompleteKeyframe() {
        if (keyframe_ <= floor_) return false;
        auto it = packets_.find(keyframe_);
        if (it == packets_.end()) return false;
        for (int64_t index = keyframe_; it != packets_.end() && it->first == index; ++it, ++index) {
            if (!it->second.marker) continue;
            dropThrough(keyframe_ - 1);
            ++stats_.abandoned;
            return true;
        }
        return false;
    }

    /** 等关键帧时：从最早的一个以 SPS 开头的包重新开始（每个关键帧前都带参数集，docs/04 §5）。 */
    bool findKeyframe() {
        for (auto it = packets_.begin(); it != packets_.end(); ++it) {
            if (!startsWithSps(it->second.payload)) continue;
            packets_.erase(packets_.begin(), it);
            floor_ = packets_.begin()->first;
            scan_ = floor_;
            missing_.erase(missing_.begin(), missing_.lower_bound(floor_));
            synced_ = true;
            return true;
        }
        return false;
    }

    static bool startsWithSps(const std::vector<uint8_t> &payload) {
        if (payload.empty()) return false;
        const uint8_t type = payload[0] & 0x1F;
        if (type == kStapA) return payload.size() > 3 && (payload[3] & 0x1F) == video::kNalSps;
        return type == video::kNalSps;
    }

    /** 放弃第一个补不上的包之前的一切；其后若已经有关键帧，立即从那里接上。 */
    void giveUp() {
        ++stats_.abandoned;
        synced_ = false;
        const int64_t lost = missing_.empty() ? highest_ : missing_.begin()->first;
        dropThrough(lost);
    }

    void dropThrough(int64_t index) {
        packets_.erase(packets_.begin(), packets_.upper_bound(index));
        missing_.erase(missing_.begin(), missing_.upper_bound(index));
        floor_ = std::max(floor_, index + 1);
        scan_ = floor_;
    }

    /** 等关键帧期间：关键帧的第一个包可能正在重传，所以到截止时间才丢掉旧包。 */
    void prune(int64_t before) {
        while (!missing_.empty() && missing_.begin()->second.since < before) dropThrough(missing_.begin()->first);
        while (!packets_.empty() && packets_.begin()->second.arrival < before) dropThrough(packets_.begin()->first);
    }

    void restartAt(int64_t index) {
        ++stats_.abandoned;
        packets_.clear();
        missing_.clear();
        synced_ = false;
        floor_ = index;
        scan_ = index;
    }

    // ---- 组帧（RFC 6184，packetization-mode=1）--------------------------------------------------------

    static constexpr uint8_t kStapA = 24;
    static constexpr uint8_t kFuA = 28;

    static void appendStartCode(std::vector<std::byte> &out) {
        static constexpr std::byte code[] = {std::byte{0}, std::byte{0}, std::byte{0}, std::byte{1}};
        out.insert(out.end(), std::begin(code), std::end(code));
    }
    static void append(std::vector<std::byte> &out, const uint8_t *data, size_t size) {
        const auto *bytes = reinterpret_cast<const std::byte *>(data);
        out.insert(out.end(), bytes, bytes + size);
    }

    bool assemble(int64_t begin, int64_t end, AssembledFrame &frame) const {
        const auto first = packets_.find(begin);
        frame.timestamp = first->second.timestamp;
        frame.payloadType = first->second.payloadType;
        size_t total = 0;
        for (auto it = first; it != packets_.end() && it->first <= end; ++it) total += it->second.payload.size() + 4;
        frame.data.reserve(total);
        bool inFragment = false;
        for (auto it = first; it != packets_.end() && it->first <= end; ++it) {
            const std::vector<uint8_t> &payload = it->second.payload;
            if (payload.empty()) continue;
            const uint8_t type = payload[0] & 0x1F;
            if (type == kFuA) {
                if (payload.size() < 2) return false;
                const bool start = (payload[1] & 0x80) != 0;
                if (start == inFragment) return false;  // 上一个分片没结束又开始，或没有开头
                if (start) {
                    appendStartCode(frame.data);
                    frame.data.push_back(static_cast<std::byte>((payload[0] & 0xE0) | (payload[1] & 0x1F)));
                }
                append(frame.data, payload.data() + 2, payload.size() - 2);
                inFragment = (payload[1] & 0x40) == 0;
                continue;
            }
            if (inFragment) return false;
            if (type == kStapA) {
                for (size_t offset = 1; offset < payload.size();) {
                    if (offset + 2 > payload.size()) return false;
                    const size_t size = readU16(payload.data() + offset);
                    offset += 2;
                    if (size == 0 || offset + size > payload.size()) return false;
                    appendStartCode(frame.data);
                    append(frame.data, payload.data() + offset, size);
                    offset += size;
                }
            } else if (type >= 1 && type <= 23) {
                appendStartCode(frame.data);
                append(frame.data, payload.data(), payload.size());
            } else {
                return false;
            }
        }
        return !inFragment && !frame.data.empty();
    }

    bool started_ = false;
    bool synced_ = false;      // 前面的帧都已完整交出，下一帧从 floor_ 开始
    int64_t highest_ = 0;      // 收到过的最大序号
    int64_t floor_ = 0;        // 小于它的都已交出或放弃
    int64_t scan_ = 0;
    int64_t keyframe_ = 0;     // 收到过的最新一个关键帧的第一个包
    std::map<int64_t, Packet> packets_;
    std::map<int64_t, Missing> missing_;
    int64_t rtt_ = kInitialRttMicros;
    int64_t interval_ = 16667;
    std::optional<uint32_t> lastTimestamp_;
    int64_t lastKeyframeRequest_ = 0;
    int64_t lastActivity_ = 0;
    int64_t silent_ = 0;
    Stats stats_;
};

}  // namespace gorc::rtp
