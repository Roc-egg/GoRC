// 还没有视频实现的平台（Android、iOS、鸿蒙、Windows，ADR-023 先做 macOS）：返回 GORC_ERR_NOT_SUPPORTED，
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

int startVideoRenderer(void *, std::function<void()>, std::shared_ptr<ReceiverCounters>,
                       std::unique_ptr<VideoRenderer> &) {
    return GORC_ERR_NOT_SUPPORTED;
}

}  // namespace gorc::video
