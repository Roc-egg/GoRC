// AVCodec 按格式创建时用的是哪个编解码器，只供统计显示。只在 platform/ohos/ 的源文件中包含。
#pragma once

#include <multimedia/player_framework/native_avcapability.h>
#include <multimedia/player_framework/native_avcodec_base.h>

#include "video/video_pipeline.hpp"

namespace gorc::platform {

/** 实例上查不到自己是谁；CreateByMime 用的就是系统推荐的那一个，与这里查到的相同。 */
inline video::CodecInfo describeCodec(bool encoder) {
    video::CodecInfo info{video::CodecKind::Unknown, "AVCodec"};
    OH_AVCapability *capability = OH_AVCodec_GetCapability(OH_AVCODEC_MIMETYPE_VIDEO_AVC, encoder);
    if (capability == nullptr) return info;
    if (const char *name = OH_AVCapability_GetName(capability)) info.name = name;
    info.kind = OH_AVCapability_IsHardware(capability) ? video::CodecKind::Hardware : video::CodecKind::Software;
    return info;
}

}  // namespace gorc::platform
