// 声音从一端到另一端（ADR-045，docs/04 §10）：两个对端在 127.0.0.1 上建链，被控端发 440 Hz，主控端解出来核对音量与丢包。
// 不碰声卡、不采集系统声音。另外两种情形：被控端没有授予（拒绝这条轨，其余照常）、主控端没有要（旧版本）。
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <functional>
#include <mutex>
#include <string>
#include <thread>

#include "gorc/engine.h"

namespace {

struct Side {
    gorc_peer *peer = nullptr;
    Side *other = nullptr;
    std::mutex mutex;
    std::condition_variable changed;
    int state = -1;
};

const gorc_channel_spec kChannels[] = {{0, "gorc-control", 1, -1}};

const gorc_peer_callbacks kCallbacks = {
    [](void *user, const char *candidate, const char *mid) {
        gorc_peer_add_remote_candidate(static_cast<Side *>(user)->other->peer, candidate, mid);
    },
    [](void *user, int state) {
        auto *side = static_cast<Side *>(user);
        {
            std::lock_guard<std::mutex> lock(side->mutex);
            side->state = state;
        }
        side->changed.notify_all();
    },
    [](void *, int) {},
    [](void *, int) {},
    [](void *, int) {},
    [](void *, int, const uint8_t *, size_t, int) {},
};

int failures = 0;

bool check(bool ok, const std::string &what) {
    std::printf("%s %s\n", ok ? "通过" : "失败", what.c_str());
    if (!ok) ++failures;
    return ok;
}

struct Pair {
    Side controller;
    Side controlled;
    std::string offer;
    std::string answer;

    Pair(bool asked, bool granted) {
        controller.other = &controlled;
        controlled.other = &controller;
        create(controller, GORC_PEER_ROLE_CONTROLLER);
        create(controlled, GORC_PEER_ROLE_CONTROLLED);
        if (asked) check(gorc_audio_enable(controller.peer) == GORC_OK, "主控端要声音");
        if (granted) check(gorc_audio_enable(controlled.peer) == GORC_OK, "被控端允许");
        char *text = nullptr;
        if (gorc_peer_create_offer(controller.peer, &text) != GORC_OK) return;
        offer = text;
        gorc_free(text);
        if (gorc_peer_create_answer(controlled.peer, offer.c_str(), &text) != GORC_OK) return;
        answer = text;
        gorc_free(text);
        gorc_peer_set_remote_answer(controller.peer, answer.c_str());
    }

    ~Pair() {
        gorc_peer_destroy(controller.peer);
        gorc_peer_destroy(controlled.peer);
    }

    bool connected() {
        for (Side *side : {&controller, &controlled}) {
            std::unique_lock<std::mutex> lock(side->mutex);
            if (!side->changed.wait_for(lock, std::chrono::seconds(15), [side] { return side->state == GORC_PEER_STATE_CONNECTED; })) return false;
        }
        return true;
    }

private:
    static void create(Side &side, int role) {
        gorc_peer_config config{};
        config.role = role;
        config.ice_transport_policy = GORC_ICE_POLICY_ALL;
        config.channels = kChannels;
        config.channel_count = 1;
        config.bind_address = "127.0.0.1";
        gorc_peer_create(&config, &kCallbacks, &side, &side.peer);
    }
};

gorc_audio_stats statsOf(Side &side) {
    gorc_audio_stats stats{};
    gorc_audio_get_stats(side.peer, &stats);
    return stats;
}

void rest(int millis) { std::this_thread::sleep_for(std::chrono::milliseconds(millis)); }

void soundArrives() {
    Pair pair(true, true);
    check(pair.offer.find("opus/48000/2") != std::string::npos && pair.answer.find("stereo=1") != std::string::npos, "协商成 Opus 立体声");
    if (!check(pair.connected(), "连得上")) return;
    check(gorc_audio_enable(pair.controller.peer) == GORC_ERR_INVALID_STATE, "协商以后不能再加");
    check(gorc_audio_sender_start(pair.controller.peer, GORC_AUDIO_SOURCE_TONE) == GORC_ERR_INVALID_STATE &&
              gorc_audio_receiver_start(pair.controlled.peer, GORC_AUDIO_OUTPUT_DISCARD) == GORC_ERR_INVALID_STATE,
          "方向不对的调用被拒绝");
    check(gorc_audio_receiver_start(pair.controller.peer, GORC_AUDIO_OUTPUT_DISCARD) == GORC_OK, "开始播放");
    rest(100);
    check(statsOf(pair.controller).peak_permille == 0, "对方没有发时不出声");
    check(gorc_audio_sender_start(pair.controlled.peer, GORC_AUDIO_SOURCE_TONE) == GORC_OK &&
              gorc_audio_sender_start(pair.controlled.peer, GORC_AUDIO_SOURCE_TONE) == GORC_OK,
          "开始发送，重复开始没有害处");
    rest(1500);
    const auto sent = statsOf(pair.controlled);
    const auto received = statsOf(pair.controller);
    std::printf("发 %llu 包，收 %llu 包，丢 %llu，补 %llu 帧，攒着 %d ms，音量 %d‰\n", static_cast<unsigned long long>(sent.packets_sent),
                static_cast<unsigned long long>(received.packets_received), static_cast<unsigned long long>(received.packets_lost),
                static_cast<unsigned long long>(received.frames_concealed), received.buffer_ms, received.peak_permille);
    check(received.packets_received >= 100, "包收得到");
    check(received.packets_lost == 0, "没有丢");
    check(received.peak_permille > 420 && received.peak_permille < 900, "音量对得上（原来是 500‰，补帧时会短暂高一点）");
    check(received.buffer_ms <= 120, "没有越攒越多");
    check(gorc_audio_sender_stop(pair.controlled.peer) == GORC_OK && gorc_audio_sender_stop(pair.controlled.peer) == GORC_OK, "停止发送");
    rest(400);
    statsOf(pair.controller);
    rest(200);
    check(statsOf(pair.controller).peak_permille == 0, "停了以后安静下来");
    check(gorc_audio_sender_start(pair.controlled.peer, GORC_AUDIO_SOURCE_TONE) == GORC_OK, "再开");
    rest(700);
    check(statsOf(pair.controller).peak_permille > 420, "声音回来了");
    check(gorc_audio_receiver_stop(pair.controller.peer) == GORC_OK, "停止播放");
}

void refusedWhenNotGranted() {
    Pair pair(true, false);
    check(pair.offer.find("m=audio") != std::string::npos && pair.answer.find("m=audio 0 ") != std::string::npos, "被控端拒绝这条轨");
    if (!check(pair.connected(), "其余照常连得上")) return;
    check(gorc_audio_sender_start(pair.controlled.peer, GORC_AUDIO_SOURCE_TONE) == GORC_ERR_NOT_FOUND, "没有轨道就发不了");
}

void absentWhenNotAsked() {
    Pair pair(false, true);
    check(pair.offer.find("m=audio") == std::string::npos && pair.answer.find("m=audio") == std::string::npos, "没有要就没有这条轨");
    if (!check(pair.connected(), "旧版本的主控端照常连得上")) return;
    check(gorc_audio_sender_start(pair.controlled.peer, GORC_AUDIO_SOURCE_TONE) == GORC_ERR_NOT_FOUND, "也发不了");
}

}  // namespace

int main() {
    std::printf("本系统%s采集播放的声音\n", gorc_audio_capture_supported() == 1 ? "可以" : "不能");
    soundArrives();
    refusedWhenNotGranted();
    absentWhenNotAsked();
    return failures == 0 ? 0 : 1;
}
