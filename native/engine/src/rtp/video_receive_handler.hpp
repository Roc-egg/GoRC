// 主控端视频轨的接收处理（docs/04 §6）：把 FrameAssembler 接到 libdatachannel 的处理链上，发出 NACK 与 PLI。
// 代替库自带的 H264RtpDepacketizer：它不请求重传，缺包的残帧也照样交出，还把跨帧乱序的包当作丢失。
#pragma once

#include <mutex>

#include <rtc/rtc.hpp>

#include "rtp/frame_assembler.hpp"

namespace gorc::rtp {

class VideoReceiveHandler final : public rtc::MediaHandler {
public:
    /** 在传输线程上调用：视频包换成组好的帧，RTCP 原样留给链上其他处理器。 */
    void incoming(rtc::message_vector &messages, const rtc::message_callback &send) override;

    FrameAssembler::Stats stats() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return assembler_.stats();
    }

private:
    mutable std::mutex mutex_;
    FrameAssembler assembler_;
    uint32_t ssrc_ = 0;
};

}  // namespace gorc::rtp
