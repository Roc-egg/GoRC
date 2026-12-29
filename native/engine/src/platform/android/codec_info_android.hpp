// MediaCodec 实例是硬件还是软件的，只供统计显示。只在 platform/android/ 的源文件中包含。
#pragma once

#include <dlfcn.h>
#include <media/NdkMediaCodec.h>

#include <string>

#include "video/video_pipeline.hpp"

namespace gorc::platform {

/**
 * AMediaCodec_getName 从 Android 9 才有，最低支持 8.0，所以运行时查找；查不到时只能说不知道。
 * NDK 没有“是不是硬件”的查询，按系统约定的命名判断：谷歌自带的软件编解码器都以这两个前缀开头。
 */
inline video::CodecInfo describeCodec(AMediaCodec *codec) {
    using GetName = media_status_t (*)(AMediaCodec *, char **);
    using ReleaseName = void (*)(AMediaCodec *, char *);
    static const auto getName = reinterpret_cast<GetName>(dlsym(RTLD_DEFAULT, "AMediaCodec_getName"));
    static const auto releaseName = reinterpret_cast<ReleaseName>(dlsym(RTLD_DEFAULT, "AMediaCodec_releaseName"));
    video::CodecInfo info{video::CodecKind::Unknown, "MediaCodec"};
    char *name = nullptr;
    if (codec == nullptr || getName == nullptr || releaseName == nullptr) return info;
    if (getName(codec, &name) != AMEDIA_OK || name == nullptr) return info;
    info.name = name;
    releaseName(codec, name);
    const bool software = info.name.rfind("c2.android.", 0) == 0 || info.name.rfind("OMX.google.", 0) == 0;
    info.kind = software ? video::CodecKind::Software : video::CodecKind::Hardware;
    return info;
}

}  // namespace gorc::platform
