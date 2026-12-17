// H.264 Annex-B 码流的切分（各平台的编码输出整理与解码输入检查共用）。
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace gorc::video {

enum H264NalType : uint8_t { kNalSlice = 1, kNalIdr = 5, kNalSps = 7, kNalPps = 8, kNalAud = 9 };

/** 一个 NAL 单元（不含起始码），指向原缓冲区。 */
struct NalUnit {
    const uint8_t *data;
    size_t size;
    uint8_t type() const { return data[0] & 0x1F; }
};

/** 按起始码（00 00 01 / 00 00 00 01）切分；空 NAL 跳过，返回的每个单元至少 1 字节。 */
inline std::vector<NalUnit> splitAnnexB(const uint8_t *data, size_t size) {
    std::vector<NalUnit> nals;
    size_t start = SIZE_MAX;
    size_t i = 0;
    while (i + 3 <= size) {
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            if (start != SIZE_MAX) {
                size_t end = i;
                while (end > start && data[end - 1] == 0) --end;  // 四字节起始码的前导 0
                if (end > start) nals.push_back({data + start, end - start});
            }
            i += 3;
            start = i;
        } else {
            ++i;
        }
    }
    if (start != SIZE_MAX && start < size) nals.push_back({data + start, size - start});
    return nals;
}

}  // namespace gorc::video
