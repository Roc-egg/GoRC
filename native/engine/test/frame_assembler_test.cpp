// rtp/frame_assembler.hpp：排序、补包、截止与组帧。用真实的 RTP / H.264 打包格式构造输入，时间由测试推进。
#include <cstdio>
#include <functional>
#include <random>
#include <string>
#include <vector>

#include "rtp/frame_assembler.hpp"

using gorc::rtp::AssembledFrame;
using gorc::rtp::FrameAssembler;

namespace {

int failures = 0;

void expect(bool condition, const std::string &message) {
    if (condition) return;
    std::fprintf(stderr, "失败：%s\n", message.c_str());
    ++failures;
}

using Bytes = std::vector<uint8_t>;

struct TestFrame {
    std::vector<Bytes> packets;
    Bytes annexB;
};

/** 按 RFC 6184 打包的发送端：每帧的 NAL 单独成包或拆成 FU-A，末包置 marker。 */
class Sender {
public:
    explicit Sender(uint16_t sequence = 100) : sequence_(sequence) {}

    TestFrame frame(bool keyframe, size_t sliceBytes) {
        TestFrame out;
        std::vector<Bytes> nals;
        if (keyframe) {
            nals.push_back({0x67, 1, 2, 3});
            nals.push_back({0x68, 4, 5});
        }
        Bytes slice{static_cast<uint8_t>(keyframe ? 0x65 : 0x41)};
        for (size_t i = 1; i < sliceBytes; ++i) slice.push_back(static_cast<uint8_t>(random_() | 1));
        nals.push_back(std::move(slice));
        for (size_t n = 0; n < nals.size(); ++n) {
            const Bytes &nal = nals[n];
            out.annexB.insert(out.annexB.end(), {0, 0, 0, 1});
            out.annexB.insert(out.annexB.end(), nal.begin(), nal.end());
            const bool lastNal = n + 1 == nals.size();
            if (nal.size() <= kMaxPayload) {
                out.packets.push_back(packet(nal, lastNal));
                continue;
            }
            for (size_t offset = 1; offset < nal.size(); offset += kMaxPayload) {
                const size_t size = std::min(kMaxPayload, nal.size() - offset);
                const bool end = offset + size == nal.size();
                Bytes payload{static_cast<uint8_t>((nal[0] & 0xE0) | 28),
                              static_cast<uint8_t>((offset == 1 ? 0x80 : 0) | (end ? 0x40 : 0) | (nal[0] & 0x1F))};
                payload.insert(payload.end(), nal.begin() + static_cast<long>(offset), nal.begin() + static_cast<long>(offset + size));
                out.packets.push_back(packet(payload, lastNal && end));
            }
        }
        timestamp_ += 1500;  // 60 fps
        return out;
    }

    /** 从当前序号跳过 packets 个、时间戳进一帧的发送端：前面那几个包属于被中断的帧。 */
    Sender renumbered(uint16_t packets) const {
        Sender next = *this;
        next.sequence_ = static_cast<uint16_t>(sequence_ + packets);
        next.timestamp_ += 1500;
        return next;
    }

    /** 只有填充的包，时间戳沿用上一帧。 */
    Bytes padding() {
        timestamp_ -= 1500;
        Bytes out = packet(Bytes(200, 0), false);
        timestamp_ += 1500;
        out[0] |= 0x20;
        out.back() = 200;
        return out;
    }

private:
    static constexpr size_t kMaxPayload = 1100;

    /** 带一个 RTP 扩展头，确认解析时跳过它。 */
    Bytes packet(const Bytes &payload, bool marker) {
        Bytes out{0x90, static_cast<uint8_t>((marker ? 0x80 : 0) | 96), static_cast<uint8_t>(sequence_ >> 8), static_cast<uint8_t>(sequence_)};
        for (int shift = 24; shift >= 0; shift -= 8) out.push_back(static_cast<uint8_t>(timestamp_ >> shift));
        out.insert(out.end(), {0, 0, 0, 7, 0xBE, 0xDE, 0, 1, 0x40, 9, 0, 0});
        out.insert(out.end(), payload.begin(), payload.end());
        ++sequence_;
        return out;
    }

    uint16_t sequence_;
    uint32_t timestamp_ = 90000;
    std::mt19937 random_{7};
};

uint16_t sequenceOf(const Bytes &packet) { return static_cast<uint16_t>((packet[2] << 8) | packet[3]); }

bool same(const AssembledFrame &actual, const TestFrame &expected) {
    if (actual.data.size() != expected.annexB.size()) return false;
    for (size_t i = 0; i < expected.annexB.size(); ++i) {
        if (static_cast<uint8_t>(actual.data[i]) != expected.annexB[i]) return false;
    }
    return true;
}

struct Receiver {
    FrameAssembler assembler;
    FrameAssembler::Output output;
    int64_t now = 1000000;

    void receive(const Bytes &packet) { assembler.insert(packet.data(), packet.size(), now, output); }
    void receive(const TestFrame &frame) {
        for (const Bytes &packet : frame.packets) receive(packet);
    }
    void wait(int64_t micros) {
        now += micros;
        assembler.poll(now, output);
    }
};

void testInOrder() {
    Sender sender;
    Receiver receiver;
    const TestFrame a = sender.frame(true, 5000);
    const TestFrame b = sender.frame(false, 40);
    receiver.receive(a);
    expect(receiver.output.frames.size() == 1, "包一到齐就交出，不等下一帧");
    receiver.receive(b);
    expect(receiver.output.frames.size() == 2 && same(receiver.output.frames[0], a) && same(receiver.output.frames[1], b), "内容与发送的一致");
    expect(receiver.output.nacks.empty() && !receiver.output.requestKeyframe, "没有丢包时不发反馈");
}

void testReorderAcrossFrames() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    const TestFrame a = sender.frame(false, 3000);
    const TestFrame b = sender.frame(false, 3000);
    // a 的最后一个包（带 marker）比 b 整帧还晚到。
    for (size_t i = 0; i + 1 < a.packets.size(); ++i) receiver.receive(a.packets[i]);
    receiver.receive(b);
    expect(receiver.output.frames.size() == 1, "前一帧没齐时后一帧先等着");
    receiver.receive(a.packets.back());
    expect(receiver.output.frames.size() == 3 && same(receiver.output.frames[1], a) && same(receiver.output.frames[2], b), "补齐后按顺序交出两帧");
    expect(!receiver.output.requestKeyframe, "乱序不应请求关键帧");
}

void testLossIsRepairedByRetransmission() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    const TestFrame a = sender.frame(false, 5000);
    receiver.receive(a.packets[0]);
    receiver.receive(a.packets[3]);
    expect(receiver.output.nacks == std::vector<uint16_t>({sequenceOf(a.packets[1]), sequenceOf(a.packets[2])}), "发现缺口立即请求缺的包");
    receiver.output.nacks.clear();
    receiver.wait(3000);
    expect(receiver.output.nacks.empty(), "没到重试间隔不重复请求");
    receiver.wait(45000);  // 初始往返按 30 ms 估计，重试间隔为它的 1.5 倍
    expect(receiver.output.nacks.size() == 2, "没补上就再请求一次");
    receiver.receive(a.packets[1]);
    receiver.receive(a.packets[2]);
    receiver.receive(a.packets[4]);
    expect(receiver.output.frames.size() == 2 && same(receiver.output.frames[1], a), "重传到达后帧完整");
    expect(!receiver.output.requestKeyframe && receiver.assembler.stats().recovered == 2, "补上了就不要关键帧");
}

/** 整帧丢失：解码器自己发现不了，必须由序号缺口发现。 */
void testWholeFrameLoss() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    const TestFrame lost = sender.frame(false, 40);
    const TestFrame next = sender.frame(false, 40);
    receiver.receive(next);
    expect(receiver.output.frames.size() == 1 && receiver.output.nacks.size() == 1, "少了一整帧时不能交出后面的帧");
    receiver.receive(lost);
    expect(receiver.output.frames.size() == 3 && same(receiver.output.frames[1], lost), "补上后按顺序交出");
}

void testGivesUpAndResumesFromKeyframe() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    const TestFrame lost = sender.frame(false, 40);
    receiver.receive(sender.frame(false, 3000));
    int64_t waited = 0;
    while (!receiver.output.requestKeyframe && waited < 1000000) {
        receiver.wait(5000);
        waited += 5000;
    }
    expect(waited >= 60000 && waited <= 500000, "在截止时间内等重传，超过才放弃（实际 " + std::to_string(waited / 1000) + " ms）");
    receiver.output.requestKeyframe = false;
    receiver.receive(sender.frame(false, 3000));
    expect(receiver.output.frames.size() == 1, "放弃之后、关键帧之前的帧都依赖缺失的画面，不能交出");
    receiver.receive(lost);
    expect(receiver.output.frames.size() == 1, "放弃后才到的旧包忽略");
    receiver.wait(310000);
    expect(receiver.output.requestKeyframe, "关键帧一直不来就隔 300 ms 再请求");
    const TestFrame key = sender.frame(true, 20000);
    const TestFrame after = sender.frame(false, 500);
    receiver.receive(key);
    receiver.receive(after);
    expect(receiver.output.frames.size() == 3 && same(receiver.output.frames[1], key) && same(receiver.output.frames[2], after), "从关键帧接上");
    expect(receiver.assembler.stats().abandoned == 1, "只放弃一次");
}

/** Wi-Fi 停住几百毫秒，请求过的重传排在恢复后的头一批里：停住的时间不算等待，否则恢复后的第一个包就会触发放弃。 */
void testSilenceDoesNotCountAsWaiting() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    const TestFrame lost = sender.frame(false, 40);
    receiver.receive(sender.frame(false, 40));
    receiver.now += 400000;
    receiver.receive(sender.frame(false, 40));
    receiver.now += 5000;
    receiver.receive(lost);
    expect(receiver.output.frames.size() == 4 && !receiver.output.requestKeyframe, "停顿之后补上的包照样有用，不要关键帧");
    // 链路一直有动静、包却补不上，仍然按截止时间放弃；帧率低时也一样。
    receiver.output.nacks.clear();
    sender.frame(false, 40);
    int64_t waited = 0;
    while (!receiver.output.requestKeyframe && waited < 1000000) {
        receiver.receive(sender.frame(false, 40));
        receiver.now += 33000;
        waited += 33000;
    }
    expect(waited <= 500000, "有动静时仍会放弃（实际 " + std::to_string(waited / 1000) + " ms）");
}

void testCompleteKeyframeSupersedesTheGap() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    sender.frame(false, 3000);  // 整帧丢失
    const TestFrame waiting = sender.frame(false, 3000);
    receiver.receive(waiting);
    const TestFrame key = sender.frame(true, 5000);
    for (size_t i = 0; i + 1 < key.packets.size(); ++i) receiver.receive(key.packets[i]);
    expect(receiver.output.frames.size() == 1, "关键帧没到齐时还在等缺口");
    receiver.receive(key.packets.back());
    expect(receiver.output.frames.size() == 2 && same(receiver.output.frames[1], key), "完整的关键帧到了就直接接上");
    expect(!receiver.output.requestKeyframe, "已经接上，不再请求关键帧");
}

/** 发送端中断了发到一半的帧，改发关键帧：序号连续，残帧不能交出。 */
void testAbortedFrameIsDropped() {
    Sender sender;
    Receiver receiver;
    receiver.receive(sender.frame(true, 3000));
    Sender aborted = sender;
    const TestFrame partial = aborted.frame(false, 8000);
    receiver.receive(partial.packets[0]);
    receiver.receive(partial.packets[1]);
    const TestFrame key = sender.renumbered(2).frame(true, 4000);
    receiver.receive(key);
    expect(receiver.output.frames.size() == 2 && same(receiver.output.frames[1], key), "丢掉残帧，从关键帧接上");
    expect(receiver.output.nacks.empty(), "没有缺口，不请求重传");
}

/** 带宽探测的填充包占着序号、没有内容：不能当成帧，也不能打断后面的画面。 */
void testPaddingBetweenFrames() {
    Sender sender;
    Receiver receiver;
    const TestFrame key = sender.frame(true, 3000);
    receiver.receive(key);
    std::vector<Bytes> padding;
    for (int i = 0; i < 3; ++i) padding.push_back(sender.padding());
    const TestFrame next = sender.frame(false, 2500);
    receiver.receive(padding[0]);
    receiver.receive(padding[2]);
    receiver.receive(next);
    expect(receiver.output.frames.size() == 1 && receiver.output.nacks.size() == 1, "丢了填充包也要先确认它不是画面");
    receiver.receive(padding[1]);
    expect(receiver.output.frames.size() == 2 && same(receiver.output.frames[1], next), "填充包之后的画面照常交出");
}

void testKeyframeItselfIsRepaired() {
    // 开头的 SPS 与中间一个分片丢了：先到的包要留着等重传。
    Receiver fresh;
    fresh.receive(Sender(50).frame(false, 40));
    Sender resumed(51);
    const TestFrame first = resumed.frame(true, 20000);
    for (size_t i = 0; i < first.packets.size(); ++i) {
        if (i != 0 && i != 5) fresh.receive(first.packets[i]);
    }
    expect(fresh.output.frames.empty() && fresh.output.nacks.size() == 2, "关键帧缺包时请求重传，不交出");
    fresh.now += 20000;
    fresh.receive(first.packets[5]);
    fresh.receive(first.packets[0]);
    expect(fresh.output.frames.size() == 1 && same(fresh.output.frames[0], first), "补齐后交出关键帧");
}

void testSequenceWrapsAround() {
    Sender sender(65530);
    Receiver receiver;
    size_t sent = 0;
    TestFrame last;
    for (int i = 0; i < 6; ++i) {
        last = sender.frame(i == 0, 3000);
        // 回绕点前后各丢一个包再补上。
        for (size_t p = 0; p < last.packets.size(); ++p) {
            if (p != 1) receiver.receive(last.packets[p]);
        }
        receiver.receive(last.packets[1]);
        ++sent;
    }
    expect(receiver.output.frames.size() == sent && same(receiver.output.frames.back(), last), "序号从 65535 回到 0 时不受影响");
}

void testMalformedInput() {
    Receiver receiver;
    receiver.receive(Bytes{});
    receiver.receive(Bytes(11, 0x80));
    receiver.receive(Bytes(40, 0xFF));
    Bytes padded(20, 0x80);
    padded[0] = 0xA0;  // 填充长度超出包长
    padded[19] = 200;
    receiver.receive(padded);
    Bytes extension(14, 0);
    extension[0] = 0x90;  // 声明有扩展头但放不下
    receiver.receive(extension);
    expect(receiver.output.frames.empty(), "格式不对的包忽略");
}

/** 随机丢包、乱序、重复，重传也会丢：交出的每一帧都必须与某个已发送的帧一字不差，且按顺序，断开处必须是关键帧。 */
void testRandomImpairment(uint32_t seed, double loss, bool retransmit) {
    std::mt19937 random(seed);
    auto chance = [&](double p) { return std::uniform_real_distribution<double>(0, 1)(random) < p; };
    Sender sender(static_cast<uint16_t>(random()));
    Receiver receiver;
    std::vector<TestFrame> sent;
    std::vector<bool> keyframes;
    std::vector<Bytes> history;
    std::vector<std::pair<int64_t, Bytes>> wire;
    bool wantKeyframe = true;
    for (int i = 0; i < 1200; ++i) {
        const TestFrame frame = sender.frame(wantKeyframe, wantKeyframe ? 30000 : 200 + random() % 8000);
        keyframes.push_back(wantKeyframe);
        wantKeyframe = false;
        sent.push_back(frame);
        for (const Bytes &packet : frame.packets) {
            history.push_back(packet);
            if (chance(loss)) continue;
            wire.emplace_back(receiver.now + (chance(0.03) ? 25000 : 10000), packet);
            if (chance(0.01)) wire.push_back(wire.back());
        }
        for (int step = 0; step < 4; ++step) {
            receiver.now += 4167;
            std::stable_sort(wire.begin(), wire.end(), [](const auto &a, const auto &b) { return a.first < b.first; });
            size_t arrived = 0;
            while (arrived < wire.size() && wire[arrived].first <= receiver.now) receiver.receive(wire[arrived++].second);
            wire.erase(wire.begin(), wire.begin() + static_cast<long>(arrived));
            for (const uint16_t sequence : receiver.output.nacks) {
                for (auto it = history.rbegin(); retransmit && it != history.rend() && it - history.rbegin() < 2048; ++it) {
                    if (sequenceOf(*it) != sequence) continue;
                    if (!chance(loss)) wire.emplace_back(receiver.now + 20000, *it);
                    break;
                }
            }
            receiver.output.nacks.clear();
            if (receiver.output.requestKeyframe) wantKeyframe = true;
            receiver.output.requestKeyframe = false;
        }
    }
    const std::string name = "随机损伤（丢包 " + std::to_string(static_cast<int>(loss * 100)) + "%，" + (retransmit ? "有" : "无") + "重传）";
    size_t cursor = 0;
    size_t skipped = 0;
    bool intact = true;
    for (const AssembledFrame &frame : receiver.output.frames) {
        size_t match = cursor;
        while (match < sent.size() && !same(frame, sent[match])) ++match;
        if (match == sent.size()) {
            intact = false;
            break;
        }
        if (match != cursor && !keyframes[match]) intact = false;  // 跳过了帧却没有从关键帧接上：会花屏
        skipped += match - cursor;
        cursor = match + 1;
    }
    expect(intact, name + "：交出的帧必须完整、有序，断开后从关键帧接上");
    const double delivered = static_cast<double>(receiver.output.frames.size()) / static_cast<double>(sent.size());
    std::printf("%s：交出 %.1f%%，跳过 %zu 帧，放弃 %llu 次\n", name.c_str(), delivered * 100, skipped,
                static_cast<unsigned long long>(receiver.assembler.stats().abandoned));
    if (retransmit) expect(delivered > 0.98, name + "：几乎全部靠重传补齐");
}

}  // namespace

int main() {
    testInOrder();
    testReorderAcrossFrames();
    testLossIsRepairedByRetransmission();
    testWholeFrameLoss();
    testGivesUpAndResumesFromKeyframe();
    testSilenceDoesNotCountAsWaiting();
    testCompleteKeyframeSupersedesTheGap();
    testAbortedFrameIsDropped();
    testPaddingBetweenFrames();
    testKeyframeItselfIsRepaired();
    testSequenceWrapsAround();
    testMalformedInput();
    for (uint32_t seed = 1; seed <= 5; ++seed) testRandomImpairment(seed, 0.02, true);
    testRandomImpairment(11, 0.05, true);
    testRandomImpairment(12, 0.02, false);
    if (failures == 0) std::printf("frame_assembler_test：通过\n");
    return failures == 0 ? 0 : 1;
}
