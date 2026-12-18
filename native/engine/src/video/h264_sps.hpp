// H.264 SPS 里的画面尺寸（ITU-T H.264 §7.3.2.1.1）。Android MediaCodec 与鸿蒙 OH_VideoDecoder 创建解码器时要给宽高，
// 从关键帧前面的 SPS 读出来；VideoToolbox、Media Foundation 自己解析，不用这里。
// SPS 来自对端，是不可信输入：越界读一律按解析失败处理。
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace gorc::video {

namespace sps_detail {

/** 去掉防竞争字节（00 00 03 → 00 00）后的 RBSP。 */
inline std::vector<uint8_t> unescape(const uint8_t *data, size_t size) {
    std::vector<uint8_t> out;
    out.reserve(size);
    int zeros = 0;
    for (size_t i = 0; i < size; ++i) {
        if (zeros >= 2 && data[i] == 3) {
            zeros = 0;
            continue;
        }
        zeros = data[i] == 0 ? zeros + 1 : 0;
        out.push_back(data[i]);
    }
    return out;
}

class BitReader {
public:
    explicit BitReader(const std::vector<uint8_t> &data) : data_(data) {}

    bool ok() const { return ok_; }

    uint32_t bits(int count) {
        uint32_t value = 0;
        for (int i = 0; i < count; ++i) value = (value << 1) | bit();
        return value;
    }

    uint32_t bit() {
        if (position_ >= data_.size() * 8) {
            ok_ = false;
            return 0;
        }
        const uint32_t value = (data_[position_ / 8] >> (7 - position_ % 8)) & 1u;
        ++position_;
        return value;
    }

    /** 无符号指数哥伦布码；超过 31 个前导 0 按解析失败处理。 */
    uint32_t ue() {
        int zeros = 0;
        while (ok_ && bit() == 0) {
            if (++zeros > 31) {
                ok_ = false;
                return 0;
            }
        }
        if (!ok_) return 0;
        return ((1u << zeros) - 1) + bits(zeros);
    }

    int32_t se() {
        const uint32_t value = ue();
        return (value & 1u) != 0 ? static_cast<int32_t>((value + 1) / 2) : -static_cast<int32_t>(value / 2);
    }

private:
    const std::vector<uint8_t> &data_;
    size_t position_ = 0;
    bool ok_ = true;
};

inline void skipScalingList(BitReader &reader, int size) {
    int last = 8;
    int next = 8;
    for (int j = 0; j < size && reader.ok(); ++j) {
        if (next != 0) next = (last + reader.se() + 256) % 256;
        last = next == 0 ? last : next;
    }
}

}  // namespace sps_detail

/** 从 SPS NAL（含 1 字节 NAL 头、不含起始码）读出裁剪后的宽高；格式不对返回 false。 */
inline bool parseSpsSize(const uint8_t *nal, size_t size, int &width, int &height) {
    if (nal == nullptr || size < 4 || (nal[0] & 0x1F) != 7) return false;
    const std::vector<uint8_t> rbsp = sps_detail::unescape(nal + 1, size - 1);
    sps_detail::BitReader reader(rbsp);
    const uint32_t profile = reader.bits(8);
    reader.bits(16);  // constraint_set 标志与 level_idc
    reader.ue();      // seq_parameter_set_id
    uint32_t chromaFormat = 1;
    if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83 ||
        profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139 || profile == 134 ||
        profile == 135) {
        chromaFormat = reader.ue();
        if (chromaFormat == 3) reader.bit();  // separate_colour_plane_flag
        reader.ue();                          // bit_depth_luma_minus8
        reader.ue();                          // bit_depth_chroma_minus8
        reader.bit();                         // qpprime_y_zero_transform_bypass_flag
        if (reader.bit() != 0) {              // seq_scaling_matrix_present_flag
            const int lists = chromaFormat == 3 ? 12 : 8;
            for (int i = 0; i < lists && reader.ok(); ++i) {
                if (reader.bit() != 0) sps_detail::skipScalingList(reader, i < 6 ? 16 : 64);
            }
        }
    }
    reader.ue();  // log2_max_frame_num_minus4
    const uint32_t pocType = reader.ue();
    if (pocType == 0) {
        reader.ue();  // log2_max_pic_order_cnt_lsb_minus4
    } else if (pocType == 1) {
        reader.bit();
        reader.se();
        reader.se();
        const uint32_t cycle = reader.ue();
        if (cycle > 255) return false;
        for (uint32_t i = 0; i < cycle && reader.ok(); ++i) reader.se();
    }
    reader.ue();   // max_num_ref_frames
    reader.bit();  // gaps_in_frame_num_value_allowed_flag
    const uint32_t widthInMbs = reader.ue() + 1;
    const uint32_t heightInMapUnits = reader.ue() + 1;
    const uint32_t frameMbsOnly = reader.bit();
    if (frameMbsOnly == 0) reader.bit();  // mb_adaptive_frame_field_flag
    reader.bit();                         // direct_8x8_inference_flag
    uint32_t cropLeft = 0;
    uint32_t cropRight = 0;
    uint32_t cropTop = 0;
    uint32_t cropBottom = 0;
    if (reader.bit() != 0) {
        cropLeft = reader.ue();
        cropRight = reader.ue();
        cropTop = reader.ue();
        cropBottom = reader.ue();
    }
    if (!reader.ok() || widthInMbs > 1024 || heightInMapUnits > 1024) return false;
    // 裁剪单位：4:2:0 / 4:2:2 横向 2 像素；纵向 4:2:0 为 2，场编码再乘 2（§7.4.2.1.1）。
    const uint32_t unitX = chromaFormat == 1 || chromaFormat == 2 ? 2 : 1;
    const uint32_t unitY = (chromaFormat == 1 ? 2 : 1) * (2 - frameMbsOnly);
    const int64_t fullWidth = static_cast<int64_t>(widthInMbs) * 16;
    const int64_t fullHeight = static_cast<int64_t>(heightInMapUnits) * 16 * (2 - frameMbsOnly);
    const int64_t croppedWidth = fullWidth - (static_cast<int64_t>(cropLeft) + cropRight) * unitX;
    const int64_t croppedHeight = fullHeight - (static_cast<int64_t>(cropTop) + cropBottom) * unitY;
    if (croppedWidth <= 0 || croppedHeight <= 0) return false;
    width = static_cast<int>(croppedWidth);
    height = static_cast<int>(croppedHeight);
    return true;
}

}  // namespace gorc::video
