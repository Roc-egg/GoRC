#include "rtp/video_receive_handler.hpp"

#include <algorithm>
#include <utility>

#include "util/clock.hpp"

namespace gorc::rtp {
namespace {

rtc::message_ptr makeNack(uint32_t ssrc, const std::vector<uint16_t> &sequences) {
    // 每个字段最多覆盖 17 个相邻序号；先按最坏情况分配，再裁到实际用到的长度。
    auto message = rtc::make_message(rtc::RtcpNack::Size(static_cast<unsigned int>(sequences.size())), rtc::Message::Control);
    auto *nack = reinterpret_cast<rtc::RtcpNack *>(message->data());
    unsigned int fields = 0;
    uint16_t pid = 0;
    for (const uint16_t sequence : sequences) nack->addMissingPacket(&fields, &pid, sequence);
    nack->preparePacket(ssrc, fields);
    message->resize(rtc::RtcpNack::Size(fields));
    return message;
}

rtc::message_ptr makePli(uint32_t ssrc) {
    auto message = rtc::make_message(rtc::RtcpPli::Size(), rtc::Message::Control);
    reinterpret_cast<rtc::RtcpPli *>(message->data())->preparePacket(ssrc);
    return message;
}

}  // namespace

void VideoReceiveHandler::incoming(rtc::message_vector &messages, const rtc::message_callback &send) {
    FrameAssembler::Output output;
    uint32_t ssrc = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        const int64_t now = clock::nowMicros();
        for (const auto &message : messages) {
            if (!message || message->type != rtc::Message::Binary || message->size() < sizeof(rtc::RtpHeader)) continue;
            ssrc_ = reinterpret_cast<const rtc::RtpHeader *>(message->data())->ssrc();
            assembler_.insert(reinterpret_cast<const uint8_t *>(message->data()), message->size(), now, output);
        }
        assembler_.poll(now, output);
        ssrc = ssrc_;
    }
    messages.erase(std::remove_if(messages.begin(), messages.end(),
                                  [](const rtc::message_ptr &message) { return !message || message->type == rtc::Message::Binary; }),
                   messages.end());
    for (AssembledFrame &frame : output.frames) {
        auto info = std::make_shared<rtc::FrameInfo>(frame.timestamp);
        info->payloadType = frame.payloadType;
        messages.push_back(rtc::make_message(std::move(frame.data), std::move(info)));
    }
    if (!output.nacks.empty()) send(makeNack(ssrc, output.nacks));
    if (output.requestKeyframe) send(makePli(ssrc));
}

}  // namespace gorc::rtp
