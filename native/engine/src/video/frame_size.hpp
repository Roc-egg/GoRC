// 编码尺寸（docs/04 §3.3）：等比缩放到长边上限，宽高取偶数，并且不超过 SDP 协商的 H.264 level 5.2。
// macOS 与 Windows 的视频源共用：两端对同一组参数算出同一个尺寸，画质控制器的预期才与实际一致。
#pragma once

#include <algorithm>
#include <cmath>

namespace gorc::video {

/**
 * H.264 level 5.2（offer 里的 profile-level-id=..34）允许的最大帧尺寸：36864 个 16×16 宏块，即 4096×2304。
 * 5K 显示器的原始分辨率超出这个范围，编码器建不起来或接收端拒绝解码，所以“原画”在这里也要缩到上限以内。
 */
constexpr int kH264MaxMacroblocks = 36864;
/** 硬件 H.264 编解码器普遍支持的最大边长。 */
constexpr int kH264MaxSide = 4096;

/** 由显示器像素尺寸与长边上限算出编码尺寸（≥ 2×2，偶数）。 */
inline void fitSize(int sourceWidth, int sourceHeight, int maxLongSide, int &width, int &height) {
    const int longSide = std::max(2, std::min(maxLongSide, kH264MaxSide));
    double scale = std::min(1.0, static_cast<double>(longSide) / std::max({sourceWidth, sourceHeight, 1}));
    // 取整到偶数后宏块数可能多出一行，按最终整数尺寸检查，超了再缩一点。
    while (true) {
        width = std::max(2, static_cast<int>(std::lround(sourceWidth * scale)) & ~1);
        height = std::max(2, static_cast<int>(std::lround(sourceHeight * scale)) & ~1);
        const int macroblocks = ((width + 15) / 16) * ((height + 15) / 16);
        if (macroblocks <= kH264MaxMacroblocks || scale < 0.01) return;
        scale *= 0.98;
    }
}

}  // namespace gorc::video
