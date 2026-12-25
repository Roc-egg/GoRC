// 不能被控的平台（如 Linux 主机上的测试）：采集、显示器枚举返回 GORC_ERR_NOT_SUPPORTED，
// 传输与数据通道照常可用。
#include "gorc/engine.h"
#include "video/display.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::video {

int startVideoSource(const SenderOptions &, EncodedFrameSink, std::unique_ptr<EncodedVideoSource> &) {
    return GORC_ERR_NOT_SUPPORTED;
}

int screenCapturePermission(bool) { return GORC_ERR_NOT_SUPPORTED; }

int listDisplays(std::vector<DisplayInfo> &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::video
