// 主控端音频轨的接收处理（docs/04 §10）：RTP 包拆出负载交给 AudioReceiver，RTCP 留给链上其他处理器。
// 不用库自带的 OpusRtpDepacketizer：它把序号丢掉了，分不清是丢了包还是对方没有声音。
#pragma once

#include <algorithm>
#include <memory>
#include <utility>

#include <rtc/rtc.hpp>

#include "audio/audio_receiver.hpp"

namespace gorc::rtp {

class AudioReceiveHandler final : public rtc::MediaHandler {
public:
    explicit AudioReceiveHandler(std::shared_ptr<audio::AudioReceiver> receiver) : receiver_(std::move(receiver)) {}

    void incoming(rtc::message_vector &messages, const rtc::message_callback &) override {
        for (const auto &message : messages) {
            if (!message || message->type != rtc::Message::Binary || message->size() < sizeof(rtc::RtpHeader)) continue;
            const auto *rtp = reinterpret_cast<const rtc::RtpHeader *>(message->data());
            size_t offset = rtp->getSize();
            if (rtp->extension()) {
                if (message->size() < offset + 4) continue;
                offset += rtp->getExtensionHeaderSize(message->size());
            }
            size_t end = message->size();
            if (rtp->padding()) end -= std::min(end, static_cast<size_t>((*message)[end - 1]));
            if (offset >= end) continue;
            receiver_->insert(rtp->seqNumber(), rtp->timestamp(), reinterpret_cast<const uint8_t *>(message->data()) + offset, end - offset);
        }
        messages.erase(std::remove_if(messages.begin(), messages.end(),
                                      [](const rtc::message_ptr &message) { return !message || message->type == rtc::Message::Binary; }),
                       messages.end());
    }

private:
    const std::shared_ptr<audio::AudioReceiver> receiver_;
};

}  // namespace gorc::rtp
