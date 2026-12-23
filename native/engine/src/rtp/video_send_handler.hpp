// 被控端视频轨的发送处理（docs/04 §4、§6）：匀速发送、重传、传输层反馈与带宽估计。
//
// - 打包好的 RTP 包先进队列，由专门的线程按节奏发出：关键帧有几百个包，一股脑发出去会冲爆路由器的队列造成丢包。
// - 每个包发出时才定下 RTP 序号与传输序号：探测用的填充包可以插在两帧之间，序号仍然连续。
// - 对端的 NACK 从最近 1024 个包里重传（SRTP 的防重放窗口也是 1024，更早的对端不会收），排在队列前面。
// - 对端的传输层反馈交给 cc::BandwidthEstimator；估计下降时立即通知，由调用方压低编码码率，不等画质控制器的下一轮。
// - 普通帧积压超过 400 ms（带宽骤降）时丢掉排队的帧并请求关键帧：发出去也只是更久以前的画面。关键帧从不丢。
#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <optional>

#include <rtc/rtc.hpp>

namespace gorc::rtp {

class VideoSendHandler final : public rtc::MediaHandler {
public:
    struct Callbacks {
        /** 可用带宽降到了 kbps；在网络线程或发送线程上调用，不得阻塞。 */
        std::function<void(int kbps)> onDecrease;
        /** 需要关键帧：丢掉了排队的帧，或对端请求（PLI/FIR，已过滤掉没必要的重复请求）。 */
        std::function<void()> requestKeyframe;
    };

    struct Network {
        /** 对端在回反馈（协商了传输层反馈且已收到）；为 false 时其余字段没有意义。 */
        bool valid = false;
        int availableKbps = 0;
        int rttMs = 0;
        double lossRate = 0;
    };

    /** twccId 为协商到的扩展 id；对端不支持时为空，此时不估计带宽，只做匀速发送与重传。 */
    VideoSendHandler(std::optional<uint8_t> twccId, Callbacks callbacks);
    ~VideoSendHandler() override;

    void incoming(rtc::message_vector &messages, const rtc::message_callback &send) override;
    void outgoing(rtc::message_vector &messages, const rtc::message_callback &send) override;

    /** 链路类型确定或切换：局域网允许更大的突发，起始估计与上限也不同。 */
    void setLink(bool lan, int startKbps, int maxKbps);
    /** 编码器当前的目标码率；没有带宽估计时按它决定节奏。 */
    void setTarget(int kbps);
    Network network() const;

    /** 停止发送线程；返回后不再调用回调与发送函数（在发送线程上调用时除外）。 */
    void stop();

private:
    struct State;
    std::shared_ptr<State> state_;
};

}  // namespace gorc::rtp
