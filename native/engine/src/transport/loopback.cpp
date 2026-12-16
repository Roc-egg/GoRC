// 数据通道回环自检（engine.h：gorc_diag_datachannel_loopback）。
//
// 两个 PeerConnection 在同一进程内直接交换 SDP 与候选，不经过信令服务器，也不配置 STUN/TURN，
// 只在 127.0.0.1 上验证本机能完成 ICE、DTLS（OpenSSL）、SCTP（usrsctp）整条链路——
// 这正是各平台交叉编译后最容易出问题的部分（docs/02 §10 Spike S1）。
#include "transport/loopback.hpp"

#include <chrono>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <random>
#include <rtc/rtc.hpp>
#include <string>

#include "gorc/engine.h"
#include "transport/rtc_logging.hpp"
#include "util/log.hpp"

namespace gorc::transport {
namespace {

constexpr const char *kTag = "diag";

struct LoopbackState {
    std::mutex mutex;
    std::condition_variable finished;
    bool done = false;
    bool success = false;
    std::string failure;
    std::string payload;
    // 应答端收到的数据通道只由回调持有，这里保留引用，防止回显前被释放。
    std::shared_ptr<rtc::DataChannel> answererChannel;
};

void finish(const std::shared_ptr<LoopbackState> &state, bool success, const std::string &failure) {
    {
        std::lock_guard<std::mutex> lock(state->mutex);
        if (state->done) return;
        state->done = true;
        state->success = success;
        state->failure = failure;
    }
    state->finished.notify_all();
}

// 随机内容防止误把旧连接或其他通道的消息当成回显。
std::string randomPayload() {
    std::random_device device;
    std::uniform_int_distribution<int> nibble(0, 15);
    std::string payload = "gorc-loopback-";
    for (int i = 0; i < 32; ++i) payload.push_back("0123456789abcdef"[nibble(device)]);
    return payload;
}

}  // namespace

int datachannelLoopback(int timeoutMs, int *elapsedMs) {
    prepareTransport();
    const auto start = std::chrono::steady_clock::now();
    auto state = std::make_shared<LoopbackState>();
    state->payload = randomPayload();

    // 不配置 iceServers，并只绑定 127.0.0.1：自检只验证协议栈本身，结果不受本机 VPN、TUN 代理、
    // 防火墙或网卡状态影响（绑定具体地址时 libjuice 只产生这一个主机候选），也不会有流量离开本机。
    rtc::Configuration config;
    config.bindAddress = "127.0.0.1";
    auto offerer = std::make_shared<rtc::PeerConnection>(config);
    auto answerer = std::make_shared<rtc::PeerConnection>(config);
    std::weak_ptr<rtc::PeerConnection> weakOfferer = offerer;
    std::weak_ptr<rtc::PeerConnection> weakAnswerer = answerer;

    // 回调里只持有弱引用，避免 PeerConnection 与回调互相持有导致无法释放。
    offerer->onLocalDescription([weakAnswerer](rtc::Description description) {
        if (auto peer = weakAnswerer.lock()) peer->setRemoteDescription(std::move(description));
    });
    offerer->onLocalCandidate([weakAnswerer](rtc::Candidate candidate) {
        if (auto peer = weakAnswerer.lock()) peer->addRemoteCandidate(std::move(candidate));
    });
    answerer->onLocalDescription([weakOfferer](rtc::Description description) {
        if (auto peer = weakOfferer.lock()) peer->setRemoteDescription(std::move(description));
    });
    answerer->onLocalCandidate([weakOfferer](rtc::Candidate candidate) {
        if (auto peer = weakOfferer.lock()) peer->addRemoteCandidate(std::move(candidate));
    });
    offerer->onStateChange([state](rtc::PeerConnection::State peerState) {
        if (peerState == rtc::PeerConnection::State::Failed) finish(state, false, "发起端连接失败");
    });

    answerer->onDataChannel([state](std::shared_ptr<rtc::DataChannel> channel) {
        std::weak_ptr<rtc::DataChannel> weakChannel = channel;
        channel->onMessage([weakChannel](rtc::message_variant message) {
            auto echo = weakChannel.lock();
            if (echo && std::holds_alternative<std::string>(message)) echo->send(std::get<std::string>(message));
        });
        std::lock_guard<std::mutex> lock(state->mutex);
        state->answererChannel = std::move(channel);
    });

    auto channel = offerer->createDataChannel("gorc-loopback");
    std::weak_ptr<rtc::DataChannel> weakChannel = channel;
    channel->onOpen([weakChannel, state] {
        if (auto open = weakChannel.lock()) open->send(state->payload);
    });
    channel->onMessage([state](rtc::message_variant message) {
        const bool matches =
            std::holds_alternative<std::string>(message) && std::get<std::string>(message) == state->payload;
        finish(state, matches, matches ? "" : "回显内容不一致");
    });
    channel->onError([state](std::string error) { finish(state, false, "数据通道错误：" + error); });

    bool completed;
    {
        std::unique_lock<std::mutex> lock(state->mutex);
        completed = state->finished.wait_for(lock, std::chrono::milliseconds(timeoutMs), [&] { return state->done; });
    }

    channel->close();
    offerer->close();
    answerer->close();
    {
        std::lock_guard<std::mutex> lock(state->mutex);
        state->answererChannel.reset();
    }

    const auto elapsed =
        std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start).count();
    if (!completed) {
        log::warn(kTag, "数据通道回环超时（" + std::to_string(timeoutMs) + " ms）");
        return GORC_ERR_TIMEOUT;
    }
    std::lock_guard<std::mutex> lock(state->mutex);
    if (!state->success) {
        log::warn(kTag, "数据通道回环失败：" + state->failure);
        return GORC_ERR_INTERNAL;
    }
    if (elapsedMs != nullptr) *elapsedMs = static_cast<int>(elapsed);
    log::info(kTag, "数据通道回环成功，耗时 " + std::to_string(elapsed) + " ms");
    return GORC_OK;
}

}  // namespace gorc::transport
