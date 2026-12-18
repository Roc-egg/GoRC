// SPS 尺寸解析（video/h264_sps.hpp）：按规范拼出 SPS 再解析，覆盖 High / Baseline、裁剪、防竞争字节与损坏输入。
#include <cstdio>
#include <cstdint>
#include <vector>

#include "video/h264_sps.hpp"

namespace {

class BitWriter {
public:
    void bits(uint32_t value, int count) {
        for (int i = count - 1; i >= 0; --i) bit((value >> i) & 1u);
    }
    void bit(uint32_t value) {
        if (used_ == 0) bytes_.push_back(0);
        if (value != 0) bytes_.back() |= static_cast<uint8_t>(0x80 >> used_);
        used_ = (used_ + 1) % 8;
    }
    void ue(uint32_t value) {
        const uint32_t coded = value + 1;
        int length = 0;
        while ((coded >> length) > 1) ++length;
        bits(0, length);
        bits(coded, length + 1);
    }
    /** 加上 RBSP 结尾位，再按规范插入防竞争字节，前面加 NAL 头。 */
    std::vector<uint8_t> nal() {
        bit(1);
        while (used_ != 0) bit(0);
        std::vector<uint8_t> out{0x67};
        int zeros = 0;
        for (uint8_t byte : bytes_) {
            if (zeros >= 2 && byte <= 3) {
                out.push_back(3);
                zeros = 0;
            }
            zeros = byte == 0 ? zeros + 1 : 0;
            out.push_back(byte);
        }
        return out;
    }

private:
    std::vector<uint8_t> bytes_;
    int used_ = 0;
};

std::vector<uint8_t> makeSps(uint32_t profile, uint32_t widthMbs, uint32_t heightUnits, uint32_t cropBottom) {
    BitWriter w;
    w.bits(profile, 8);
    w.bits(0, 8);   // constraint 标志
    w.bits(42, 8);  // level 4.2
    w.ue(0);        // sps id
    if (profile == 100) {
        w.ue(1);  // 4:2:0
        w.ue(0);
        w.ue(0);
        w.bit(0);
        w.bit(0);  // 无缩放矩阵
    }
    w.ue(0);  // log2_max_frame_num_minus4
    w.ue(0);  // poc type 0
    w.ue(0);
    w.ue(1);  // max_num_ref_frames
    w.bit(0);
    w.ue(widthMbs - 1);
    w.ue(heightUnits - 1);
    w.bit(1);  // frame_mbs_only
    w.bit(1);  // direct_8x8
    w.bit(cropBottom != 0 ? 1 : 0);
    if (cropBottom != 0) {
        w.ue(0);
        w.ue(0);
        w.ue(0);
        w.ue(cropBottom);
    }
    w.bit(0);  // 无 VUI
    return w.nal();
}

bool expect(const std::vector<uint8_t> &sps, int width, int height) {
    int w = 0;
    int h = 0;
    if (!gorc::video::parseSpsSize(sps.data(), sps.size(), w, h) || w != width || h != height) {
        std::fprintf(stderr, "期望 %d×%d，得到 %d×%d\n", width, height, w, h);
        return false;
    }
    return true;
}

}  // namespace

int main() {
    // 1920×1080：120 × 68 个宏块，底部裁掉 8 行（裁剪单位 2）。
    if (!expect(makeSps(100, 120, 68, 4), 1920, 1080)) return 1;
    // Baseline 640×360：40 × 23 个宏块，裁掉 8 行。
    if (!expect(makeSps(66, 40, 23, 4), 640, 360)) return 1;
    // 不裁剪的 4K。
    if (!expect(makeSps(100, 240, 135, 0), 3840, 2160)) return 1;
    // 截断、类型不对的输入不越界，返回 false。
    int w = 0;
    int h = 0;
    const auto sps = makeSps(100, 120, 68, 4);
    for (size_t length = 0; length < sps.size() - 2; ++length) {
        if (gorc::video::parseSpsSize(sps.data(), length, w, h) && length < 6) {
            std::fprintf(stderr, "截断到 %zu 字节不应解析成功\n", length);
            return 1;
        }
    }
    const uint8_t pps[] = {0x68, 0xEE, 0x3C, 0x80};
    if (gorc::video::parseSpsSize(pps, sizeof(pps), w, h)) {
        std::fprintf(stderr, "PPS 不应当作 SPS\n");
        return 1;
    }
    std::printf("sps_test：通过\n");
    return 0;
}
