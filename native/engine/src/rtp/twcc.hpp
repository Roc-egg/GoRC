// 传输层反馈（transport-wide congestion control，draft-holmer-rmcat-transport-wide-cc-extensions-01；docs/04 §4）。
//
// 发送端给每个包加一个连续的传输序号（RTP 扩展，2 字节），接收端定期回一个 RTCP 报文，逐包说明到没到、何时到。
// 浏览器原生支持同一格式。这里只有编解码与接收端的登记，纯逻辑、不碰网络；报文内容来自对端，解码时逐项检查长度。
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <iterator>
#include <map>
#include <optional>
#include <vector>

namespace gorc::rtp {

/** 扩展的 URI；offer 里的 id 由我们定，answer 沿用。 */
constexpr const char *kTwccUri = "http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01";
constexpr uint8_t kRtcpTransportFeedback = 205;
constexpr uint8_t kTwccFormat = 15;

namespace twcc_detail {
constexpr int64_t kDeltaMicros = 250;
constexpr int64_t kReferenceMicros = 64000;
constexpr int kMaxRun = 0x1FFF;
constexpr size_t kHeaderBytes = 20;

inline void put16(std::vector<uint8_t> &out, uint16_t value) {
    out.push_back(static_cast<uint8_t>(value >> 8));
    out.push_back(static_cast<uint8_t>(value & 0xFF));
}
inline uint16_t get16(const uint8_t *p) { return static_cast<uint16_t>((p[0] << 8) | p[1]); }
inline uint32_t get32(const uint8_t *p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) | (static_cast<uint32_t>(p[2]) << 8) | p[3];
}
}  // namespace twcc_detail

/** 解码后的反馈：从 baseSequence 起每个包的到达时刻（微秒，接收端时钟，只有差值有意义）；没到的为空。 */
struct TwccFeedback {
    uint16_t baseSequence = 0;
    std::vector<std::optional<int64_t>> arrivals;
};

/**
 * 编码一个反馈报文。arrivals 从 baseSequence 起，首尾都应是到达的包。相邻到达差超过 ±8 秒时表示不了，
 * 那之后的包不写，返回实际写入的个数。
 */
inline size_t encodeTwcc(uint32_t mediaSsrc, uint8_t feedbackCount, uint16_t baseSequence,
                         const std::vector<std::optional<int64_t>> &arrivals, std::vector<uint8_t> &out) {
    using namespace twcc_detail;
    out.clear();
    const auto first = std::find_if(arrivals.begin(), arrivals.end(), [](const auto &a) { return a.has_value(); });
    if (first == arrivals.end()) return 0;
    const int64_t reference = **first / kReferenceMicros;
    std::vector<uint8_t> symbols;
    std::vector<int> deltas;
    int64_t previous = reference * kReferenceMicros;
    for (const auto &arrival : arrivals) {
        if (!arrival) {
            symbols.push_back(0);
            continue;
        }
        const int64_t difference = *arrival - previous;
        const int64_t ticks = (difference >= 0 ? difference + kDeltaMicros / 2 : difference - kDeltaMicros / 2) / kDeltaMicros;
        if (ticks > INT16_MAX || ticks < INT16_MIN) break;
        symbols.push_back(ticks >= 0 && ticks <= 255 ? 1 : 2);
        deltas.push_back(static_cast<int>(ticks));
        previous += ticks * kDeltaMicros;  // 按量化后的值累加，误差不积累
    }
    const uint32_t reference24 = static_cast<uint32_t>(reference) & 0xFFFFFF;
    out.reserve(kHeaderBytes + symbols.size() * 2);
    out.push_back(0x80 | kTwccFormat);
    out.push_back(kRtcpTransportFeedback);
    put16(out, 0);  // 长度最后填
    for (int i = 0; i < 2; ++i) {
        put16(out, static_cast<uint16_t>(mediaSsrc >> 16));
        put16(out, static_cast<uint16_t>(mediaSsrc & 0xFFFF));
    }
    put16(out, baseSequence);
    put16(out, static_cast<uint16_t>(symbols.size()));
    out.push_back(static_cast<uint8_t>(reference24 >> 16));
    out.push_back(static_cast<uint8_t>((reference24 >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(reference24 & 0xFF));
    out.push_back(feedbackCount);
    for (size_t i = 0; i < symbols.size();) {
        size_t run = 1;
        while (i + run < symbols.size() && symbols[i + run] == symbols[i] && run < static_cast<size_t>(kMaxRun)) ++run;
        if (run >= 7) {
            put16(out, static_cast<uint16_t>((symbols[i] << 13) | run));
            i += run;
            continue;
        }
        // 2 比特状态向量，每块 7 个；末尾不足补 0，包数由头部的个数限定。
        uint16_t chunk = 0xC000;
        for (size_t k = 0; k < 7 && i + k < symbols.size(); ++k) {
            chunk = static_cast<uint16_t>(chunk | (symbols[i + k] << (12 - 2 * k)));
        }
        put16(out, chunk);
        i += 7;
    }
    size_t next = 0;
    for (const uint8_t symbol : symbols) {
        if (symbol == 0) continue;
        const int delta = deltas[next++];
        if (symbol == 1) {
            out.push_back(static_cast<uint8_t>(delta));
        } else {
            put16(out, static_cast<uint16_t>(static_cast<int16_t>(delta)));
        }
    }
    const size_t padding = (4 - out.size() % 4) % 4;
    if (padding > 0) {
        out.insert(out.end(), padding - 1, uint8_t{0});
        out.push_back(static_cast<uint8_t>(padding));
        out[0] |= 0x20;
    }
    const auto words = static_cast<uint16_t>(out.size() / 4 - 1);
    out[2] = static_cast<uint8_t>(words >> 8);
    out[3] = static_cast<uint8_t>(words & 0xFF);
    return symbols.size();
}

/** 解码一个 RTCP 报文（data 指向它的头，size 为它的长度）；不是传输层反馈或内容不完整时返回空。 */
inline std::optional<TwccFeedback> decodeTwcc(const uint8_t *data, size_t size) {
    using namespace twcc_detail;
    if (size < kHeaderBytes || (data[0] >> 6) != 2 || (data[0] & 0x1F) != kTwccFormat || data[1] != kRtcpTransportFeedback) {
        return std::nullopt;
    }
    TwccFeedback feedback;
    feedback.baseSequence = get16(data + 12);
    const size_t count = get16(data + 14);
    // 24 位有符号数，单位 64 ms。
    int32_t reference = static_cast<int32_t>((data[16] << 16) | (data[17] << 8) | data[18]);
    if ((reference & 0x800000) != 0) reference -= 0x1000000;
    std::vector<uint8_t> symbols;
    symbols.reserve(count);
    size_t offset = kHeaderBytes;
    while (symbols.size() < count) {
        if (offset + 2 > size) return std::nullopt;
        const uint16_t chunk = get16(data + offset);
        offset += 2;
        if ((chunk & 0x8000) == 0) {
            const auto symbol = static_cast<uint8_t>((chunk >> 13) & 3);
            const size_t run = std::min<size_t>(chunk & kMaxRun, count - symbols.size());
            if (run == 0) return std::nullopt;
            symbols.insert(symbols.end(), run, symbol);
        } else if ((chunk & 0x4000) == 0) {
            for (int bit = 13; bit >= 0 && symbols.size() < count; --bit) symbols.push_back(static_cast<uint8_t>((chunk >> bit) & 1));
        } else {
            for (int shift = 12; shift >= 0 && symbols.size() < count; shift -= 2) {
                symbols.push_back(static_cast<uint8_t>((chunk >> shift) & 3));
            }
        }
    }
    int64_t time = static_cast<int64_t>(reference) * kReferenceMicros;
    feedback.arrivals.reserve(count);
    for (const uint8_t symbol : symbols) {
        if (symbol == 1) {
            if (offset + 1 > size) return std::nullopt;
            time += data[offset] * kDeltaMicros;
            offset += 1;
        } else if (symbol == 2) {
            if (offset + 2 > size) return std::nullopt;
            time += static_cast<int16_t>(get16(data + offset)) * kDeltaMicros;
            offset += 2;
        } else {
            feedback.arrivals.emplace_back(std::nullopt);
            continue;
        }
        feedback.arrivals.emplace_back(time);
    }
    return feedback;
}

/** 16 位序号展开成不回绕的 64 位，以见过的最大序号为基准。 */
class SequenceUnwrapper {
public:
    int64_t unwrap(uint16_t sequence) {
        if (!last_) {
            last_ = (int64_t{1} << 32) + sequence;
            return *last_;
        }
        const auto delta = static_cast<int16_t>(static_cast<uint16_t>(sequence - static_cast<uint16_t>(*last_)));
        const int64_t value = *last_ + delta;
        if (delta > 0) last_ = value;
        return value;
    }

private:
    std::optional<int64_t> last_;
};

/** 接收端：登记每个包的到达时刻，每 50 ms（或攒够 100 个包）生成一次反馈。 */
class TwccRecorder {
public:
    void record(uint16_t sequence, int64_t now) {
        const int64_t index = unwrapper_.unwrap(sequence);
        if (!arrivals_.emplace(index, now).second) return;  // 重复
        if (!next_ || index < *next_) {
            // 上一次反馈里报成“没到”的包后来到了：下一次从它开始重报，发送端据此更正。
            if (!next_ || *next_ - index < static_cast<int64_t>(kMaxHistory)) next_ = index;
        }
        ++pending_;
        while (arrivals_.size() > kMaxHistory) arrivals_.erase(arrivals_.begin());
    }

    /** 到时间就写出一个反馈报文；没有新包或没到时间返回 false。 */
    bool poll(uint32_t mediaSsrc, int64_t now, std::vector<uint8_t> &out) {
        if (pending_ == 0 || !next_) return false;
        if (lastFeedback_ != 0 && now - lastFeedback_ < kIntervalMicros && pending_ < kMaxPending) return false;
        auto it = arrivals_.lower_bound(*next_);
        if (it == arrivals_.end()) {
            pending_ = 0;
            return false;
        }
        const int64_t base = it->first;
        std::vector<std::optional<int64_t>> list;
        for (; it != arrivals_.end() && it->first - base < kMaxReported; ++it) {
            list.resize(static_cast<size_t>(it->first - base));
            list.emplace_back(it->second);
        }
        const size_t written = encodeTwcc(mediaSsrc, feedbackCount_++, static_cast<uint16_t>(base), list, out);
        next_ = base + static_cast<int64_t>(written);
        pending_ = 0;
        lastFeedback_ = now;
        return written > 0;
    }

private:
    static constexpr int64_t kIntervalMicros = 50000;
    static constexpr int kMaxPending = 100;
    static constexpr size_t kMaxHistory = 1000;
    /** 单个反馈最多描述这么多包，报文不超过一个 MTU。 */
    static constexpr int64_t kMaxReported = 400;

    SequenceUnwrapper unwrapper_;
    std::map<int64_t, int64_t> arrivals_;
    std::optional<int64_t> next_;
    int pending_ = 0;
    int64_t lastFeedback_ = 0;
    uint8_t feedbackCount_ = 0;
};

/** 在 RTP 包里找一字节或两字节格式的扩展，返回值在包里的偏移（长度至少 minBytes）；没有返回空。 */
inline std::optional<size_t> findRtpExtension(const uint8_t *data, size_t size, int id, size_t minBytes) {
    using twcc_detail::get16;
    if (size < 12 || (data[0] & 0x10) == 0) return std::nullopt;
    size_t offset = 12 + static_cast<size_t>(data[0] & 0x0F) * 4;
    if (offset + 4 > size) return std::nullopt;
    const uint16_t profile = get16(data + offset);
    const size_t end = offset + 4 + static_cast<size_t>(get16(data + offset + 2)) * 4;
    offset += 4;
    if (end > size) return std::nullopt;
    const bool oneByte = profile == 0xBEDE;
    if (!oneByte && (profile & 0xFFF0) != 0x1000) return std::nullopt;
    while (offset < end) {
        if (data[offset] == 0) {  // 填充
            ++offset;
            continue;
        }
        int current = 0;
        size_t length = 0;
        if (oneByte) {
            current = data[offset] >> 4;
            length = static_cast<size_t>(data[offset] & 0x0F) + 1;
            if (current == 15) return std::nullopt;
            offset += 1;
        } else {
            if (offset + 2 > end) return std::nullopt;
            current = data[offset];
            length = data[offset + 1];
            offset += 2;
        }
        if (offset + length > end) return std::nullopt;
        if (current == id) return length >= minBytes ? std::optional<size_t>(offset) : std::nullopt;
        offset += length;
    }
    return std::nullopt;
}

/** 复制一个 RTP 包并加上 2 字节的扩展，valueOffset 返回值所在的位置（发送时填、重传时改）。包格式不对返回空。 */
inline std::vector<uint8_t> withTwccExtension(const uint8_t *data, size_t size, int id, size_t &valueOffset) {
    using namespace twcc_detail;
    if (size < 12 || (data[0] >> 6) != 2) return {};
    const size_t fixed = 12 + static_cast<size_t>(data[0] & 0x0F) * 4;
    if (fixed > size) return {};
    std::vector<uint8_t> out;
    out.reserve(size + 8);
    out.insert(out.end(), data, data + fixed);
    size_t body = fixed;
    if ((data[0] & 0x10) == 0) {
        out[0] |= 0x10;
        put16(out, 0xBEDE);
        put16(out, 1);
        valueOffset = out.size() + 1;
        out.insert(out.end(), {static_cast<uint8_t>((id << 4) | 1), 0, 0, 0});
    } else {
        if (fixed + 4 > size) return {};
        const uint16_t profile = get16(data + fixed);
        const uint16_t words = get16(data + fixed + 2);
        body = fixed + 4 + static_cast<size_t>(words) * 4;
        if (body > size) return {};
        put16(out, profile);
        put16(out, static_cast<uint16_t>(words + 1));
        out.insert(out.end(), data + fixed + 4, data + body);
        // 原有扩展已按 4 字节对齐，在后面接一个 4 字节的元素。
        if (profile == 0xBEDE) {
            valueOffset = out.size() + 1;
            out.insert(out.end(), {static_cast<uint8_t>((id << 4) | 1), 0, 0, 0});
        } else {
            valueOffset = out.size() + 2;
            out.insert(out.end(), {static_cast<uint8_t>(id), 2, 0, 0});
        }
    }
    out.insert(out.end(), data + body, data + size);
    return out;
}

}  // namespace gorc::rtp
