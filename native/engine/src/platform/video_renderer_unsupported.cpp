// 还没有视频接收实现的平台（Linux 等）：返回 GORC_ERR_NOT_SUPPORTED，传输与数据通道照常可用。
#include "gorc/engine.h"
#include "video/video_pipeline.hpp"

namespace gorc::video {

int startVideoRenderer(void *, std::function<void()>, std::shared_ptr<ReceiverCounters>,
                       std::unique_ptr<VideoRenderer> &) {
    return GORC_ERR_NOT_SUPPORTED;
}

}  // namespace gorc::video
