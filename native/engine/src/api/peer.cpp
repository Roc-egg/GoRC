// C API 入口：对端连接、数据通道与视频（engine.h）。参数校验与异常拦截在这里，C++ 异常不得穿过 C 边界。
#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <string>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "transport/peer.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/display.hpp"
#include "video/video_pipeline.hpp"

struct gorc_peer {
    std::shared_ptr<gorc::transport::Peer> peer;
};

namespace {

constexpr const char *kTag = "engine";

template <typename Body>
int guarded(const char *operation, Body body) {
    try {
        return body();
    } catch (const std::exception &error) {
        // libdatachannel 的异常消息可能带 SDP 片段或地址，只记操作名与异常类型的大致信息（地址会被打码）。
        gorc::log::error(kTag, std::string(operation) + " 异常：" + error.what());
    } catch (...) {
        gorc::log::error(kTag, std::string(operation) + " 未知异常");
    }
    return GORC_ERR_INTERNAL;
}

// 交给调用方的字符串用 malloc 分配，由 gorc_free 释放：调用方（JNI、Kotlin/Native）不链接 C++ 运行时的 delete。
int copyOut(const std::string &value, char **out) {
    auto *buffer = static_cast<char *>(std::malloc(value.size() + 1));
    if (buffer == nullptr) return GORC_ERR_INTERNAL;
    std::memcpy(buffer, value.c_str(), value.size() + 1);
    *out = buffer;
    return GORC_OK;
}

// 复制 UTF-8 名称：放不下时截断在完整字符处，结尾补 0。
void copyName(const std::string &name, char *out, size_t size) {
    size_t length = std::min(name.size(), size - 1);
    // 截断点落在多字节字符中间（后续字节形如 10xxxxxx）时往前退到字符开头。
    while (length > 0 && length < name.size() && (static_cast<unsigned char>(name[length]) & 0xC0) == 0x80) --length;
    std::memcpy(out, name.data(), length);
    out[length] = '\0';
}

// 推流参数的合理范围：上限防止误传的大数让编码器建不起来，下限防止编出不可用的画面。≤ 0 返回 0（取默认值或保持不变）。
int limitLongSide(int value) { return value > 0 ? std::clamp(value, 160, 7680) : 0; }
int limitFps(int value) { return value > 0 ? std::min(value, 240) : 0; }
int limitBitrate(int value) { return value > 0 ? std::clamp(value, 100, 200000) : 0; }

}  // namespace

extern "C" {

GORC_API int gorc_peer_create(const gorc_peer_config *config, const gorc_peer_callbacks *callbacks, void *user,
                              gorc_peer **out) {
    if (config == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    *out = nullptr;
    return guarded("创建对端连接", [&] {
        gorc_peer_callbacks copied{};
        if (callbacks != nullptr) copied = *callbacks;
        std::shared_ptr<gorc::transport::Peer> peer;
        const int result = gorc::transport::Peer::create(*config, copied, user, peer);
        if (result != GORC_OK) return result;
        auto handle = std::make_unique<gorc_peer>();
        handle->peer = std::move(peer);
        *out = handle.release();
        return GORC_OK;
    });
}

GORC_API int gorc_peer_create_offer(gorc_peer *peer, char **sdp_out) {
    if (peer == nullptr || sdp_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    *sdp_out = nullptr;
    return guarded("生成 offer", [&] {
        std::string sdp;
        const int result = peer->peer->createOffer(sdp);
        return result == GORC_OK ? copyOut(sdp, sdp_out) : result;
    });
}

GORC_API int gorc_peer_create_answer(gorc_peer *peer, const char *offer_sdp, char **sdp_out) {
    if (peer == nullptr || offer_sdp == nullptr || sdp_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    *sdp_out = nullptr;
    return guarded("生成 answer", [&] {
        std::string sdp;
        const int result = peer->peer->createAnswer(offer_sdp, sdp);
        return result == GORC_OK ? copyOut(sdp, sdp_out) : result;
    });
}

GORC_API int gorc_peer_set_remote_answer(gorc_peer *peer, const char *answer_sdp) {
    if (peer == nullptr || answer_sdp == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("设置 answer", [&] { return peer->peer->setRemoteAnswer(answer_sdp); });
}

GORC_API int gorc_peer_add_remote_candidate(gorc_peer *peer, const char *candidate, const char *mid) {
    if (peer == nullptr || candidate == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("添加对端候选",
                   [&] { return peer->peer->addRemoteCandidate(candidate, mid != nullptr ? mid : ""); });
}

GORC_API int gorc_peer_remote_fingerprint(gorc_peer *peer, char **out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    *out = nullptr;
    return guarded("读取对端指纹", [&] {
        std::string fingerprint;
        const int result = peer->peer->remoteFingerprint(fingerprint);
        return result == GORC_OK ? copyOut(fingerprint, out) : result;
    });
}

GORC_API void gorc_peer_destroy(gorc_peer *peer) {
    if (peer == nullptr) return;
    std::unique_ptr<gorc_peer> handle(peer);
    guarded("关闭对端连接", [&] {
        handle->peer->destroy();
        return GORC_OK;
    });
}

GORC_API void gorc_free(void *pointer) { std::free(pointer); }

GORC_API int gorc_channel_send(gorc_peer *peer, int channel_id, const uint8_t *data, size_t length, int binary) {
    if (peer == nullptr || (data == nullptr && length > 0)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("数据通道发送", [&] {
        return peer->peer->send(channel_id, reinterpret_cast<const std::byte *>(data), length, binary != 0);
    });
}

GORC_API int gorc_channel_buffered_amount(gorc_peer *peer, int channel_id, size_t *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取发送缓冲", [&] { return peer->peer->bufferedAmount(channel_id, *out); });
}

GORC_API int gorc_video_sender_start(gorc_peer *peer, const gorc_video_sender_config *config) {
    if (peer == nullptr || config == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    if (config->source < GORC_VIDEO_SOURCE_SCREEN || config->source > GORC_VIDEO_SOURCE_TEST_NOISE) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    gorc::video::SenderOptions options;
    options.source = config->source;
    // 起始参数；会话中由画质控制器经 gorc_video_sender_set_target 调整（docs/04 §3）。
    if (const int value = limitLongSide(config->max_long_side); value > 0) options.maxLongSide = value;
    if (const int value = limitFps(config->fps); value > 0) options.fps = value;
    if (const int value = limitBitrate(config->bitrate_kbps); value > 0) options.bitrateKbps = value;
    options.showCursor = config->show_cursor != 0;
    return guarded("开始视频发送", [&] { return peer->peer->startVideoSender(options); });
}

GORC_API int gorc_video_sender_stop(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("停止视频发送", [&] { return peer->peer->stopVideoSender(); });
}

GORC_API int gorc_video_sender_request_keyframe(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("请求关键帧", [&] { return peer->peer->requestKeyframe(); });
}

GORC_API int gorc_video_receiver_start(gorc_peer *peer, void *render_target) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("开始视频接收", [&] { return peer->peer->startVideoReceiver(render_target); });
}

GORC_API int gorc_video_receiver_stop(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("停止视频接收", [&] { return peer->peer->stopVideoReceiver(); });
}

GORC_API int gorc_video_get_stats(gorc_peer *peer, gorc_video_stats *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取视频统计", [&] {
        *out = gorc_video_stats{};
        peer->peer->videoStats(*out);
        return GORC_OK;
    });
}

GORC_API int gorc_screen_capture_permission(int request) {
    return guarded("查询屏幕采集权限", [&] { return gorc::video::screenCapturePermission(request != 0); });
}

GORC_API int gorc_screen_capture_stop(void) {
#if defined(__OHOS__) || defined(GORC_LINUX_DESKTOP)
    return guarded("结束屏幕共享", [] { return gorc::video::stopScreenCapture(); });
#else
    return GORC_ERR_NOT_SUPPORTED;
#endif
}

GORC_API int gorc_screen_feed_set_state([[maybe_unused]] int state) {
#if defined(__APPLE__) && TARGET_OS_IOS
    if (state < GORC_SCREEN_FEED_NONE || state > GORC_SCREEN_FEED_ACTIVE) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("设置屏幕画面来源", [&] { return gorc::video::setScreenFeedState(state); });
#else
    return GORC_ERR_NOT_SUPPORTED;
#endif
}

GORC_API int gorc_screen_frame_submit([[maybe_unused]] void *pixel_buffer, [[maybe_unused]] int orientation) {
#if defined(__APPLE__) && TARGET_OS_IOS
    if (pixel_buffer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("送入屏幕画面", [&] { return gorc::video::submitScreenFrame(pixel_buffer, orientation); });
#else
    return GORC_ERR_NOT_SUPPORTED;
#endif
}

GORC_API int gorc_video_sender_set_target(gorc_peer *peer, int max_long_side, int fps, int bitrate_kbps) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("调整视频发送", [&] {
        return peer->peer->setVideoSenderTarget(limitLongSide(max_long_side), limitFps(fps), limitBitrate(bitrate_kbps));
    });
}

GORC_API int64_t gorc_clock_now_us(void) { return gorc::clock::nowMicros(); }

GORC_API int gorc_video_get_latency(gorc_peer *peer, gorc_video_latency *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取延迟统计", [&] {
        gorc_video_latency latency{};
        peer->peer->videoLatency(latency);
        *out = latency;
        return GORC_OK;
    });
}

GORC_API int gorc_video_get_details(gorc_peer *peer, gorc_video_details *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取编解码细节", [&] {
        const gorc::transport::Peer::VideoDetails details = peer->peer->videoDetails();
        *out = gorc_video_details{};
        out->encoder_kind = static_cast<int>(details.encoder.kind);
        copyName(details.encoder.name, out->encoder_name, sizeof(out->encoder_name));
        out->encoder_us = details.encoderMicros;
        out->decoder_kind = static_cast<int>(details.decoder.kind);
        copyName(details.decoder.name, out->decoder_name, sizeof(out->decoder_name));
        out->bytes_received = details.bytesReceived;
        return GORC_OK;
    });
}

GORC_API int gorc_peer_get_network(gorc_peer *peer, gorc_network_state *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取网络状况", [&] {
        gorc_network_state state{};
        const int result = peer->peer->networkState(state);
        if (result == GORC_OK) *out = state;
        return result;
    });
}

GORC_API int gorc_video_sender_show_cursor(gorc_peer *peer, int show) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("切换画面里的光标", [&] { return peer->peer->showVideoSenderCursor(show != 0); });
}

GORC_API int gorc_display_list(gorc_display_info *out, size_t capacity, size_t *count) {
    if (count == nullptr || (out == nullptr && capacity > 0)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("枚举显示器", [&] {
        std::vector<gorc::video::DisplayInfo> displays;
        const int result = gorc::video::listDisplays(displays);
        if (result != GORC_OK) return result;
        // 主显示器在前，其余按桌面上从左到右、从上到下（docs/03 §9.2 的 displays 列表顺序）。
        std::stable_sort(displays.begin(), displays.end(), [](const auto &a, const auto &b) {
            if (a.primary != b.primary) return a.primary;
            return a.x != b.x ? a.x < b.x : a.y < b.y;
        });
        *count = displays.size();
        for (size_t i = 0; i < displays.size() && i < capacity; ++i) {
            const auto &display = displays[i];
            gorc_display_info &info = out[i];
            info = gorc_display_info{};
            info.id = display.id;
            info.x = display.x;
            info.y = display.y;
            info.width = display.width;
            info.height = display.height;
            info.refresh_rate = display.refreshRate > 0 ? display.refreshRate : gorc::video::kDefaultRefreshRate;
            info.scale_percent = display.scalePercent > 0 ? display.scalePercent : 100;
            info.primary = display.primary ? 1 : 0;
            copyName(display.name, info.name, sizeof(info.name));
        }
        return GORC_OK;
    });
}

GORC_API int gorc_video_sender_select_display(gorc_peer *peer, int64_t display_id) {
    if (peer == nullptr || display_id < 0) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("切换采集的显示器", [&] { return peer->peer->selectVideoSenderDisplay(display_id); });
}

GORC_API int gorc_video_sender_get_state(gorc_peer *peer, gorc_video_sender_state *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取视频发送状态", [&] {
        *out = gorc_video_sender_state{};
        return peer->peer->videoSenderState(*out);
    });
}

GORC_API int gorc_audio_enable(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("启用声音", [&] { return peer->peer->enableAudio(); });
}

GORC_API int gorc_audio_capture_supported(void) {
    return guarded("查询声音采集", [] { return gorc::audio::captureSupported() ? 1 : 0; });
}

GORC_API int gorc_audio_sender_start(gorc_peer *peer, int source) {
    if (peer == nullptr || (source != GORC_AUDIO_SOURCE_SYSTEM && source != GORC_AUDIO_SOURCE_TONE)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("开始发送声音", [&] { return peer->peer->startAudioSender(source == GORC_AUDIO_SOURCE_TONE); });
}

GORC_API int gorc_audio_sender_stop(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("停止发送声音", [&] { return peer->peer->stopAudioSender(); });
}

GORC_API int gorc_audio_receiver_start(gorc_peer *peer, int output) {
    if (peer == nullptr || (output != GORC_AUDIO_OUTPUT_DEVICE && output != GORC_AUDIO_OUTPUT_DISCARD)) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("开始播放声音", [&] { return peer->peer->startAudioReceiver(output == GORC_AUDIO_OUTPUT_DISCARD); });
}

GORC_API int gorc_audio_receiver_stop(gorc_peer *peer) {
    if (peer == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("停止播放声音", [&] { return peer->peer->stopAudioReceiver(); });
}

GORC_API int gorc_audio_get_stats(gorc_peer *peer, gorc_audio_stats *out) {
    if (peer == nullptr || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    return guarded("读取声音统计", [&] {
        peer->peer->audioStats(*out);
        return GORC_OK;
    });
}

}  // extern "C"
