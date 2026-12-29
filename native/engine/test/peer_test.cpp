// 经公开 C API 建立两个对端连接（127.0.0.1，不经服务器）：
// 1. offer/answer 与 Trickle ICE 候选直接在进程内交换，主控端的候选先于 answer 到达被控端，验证引擎的暂存；
// 2. 5 条预协商数据通道两端都打开，并在每条上双向收发；
// 3. 对端 DTLS 指纹与对方 SDP 中的 a=fingerprint 一致（docs/03 §6.6）；
// 4. 支持视频的平台（macOS、装有“媒体基础”的 Windows）上，被控端用合成画面走平台 H.264 编码 → RTP，主控端组帧并解码成功若干帧；
//    推流中调整参数（画质档位）后状态随之更新，缩小尺寸后主控端解出新尺寸的画面；
// 5. 显示器枚举的结果自洽，输入映射与推流都能按显示器 id 切换，不存在的显示器返回 GORC_ERR_NOT_FOUND；
// 6. 日志里没有未打码的地址。
// 不做真实屏幕采集：那会弹出系统“屏幕录制”授权窗口。只用标准 C++ 线程原语，Windows 上同样运行（没有视频实现时跳过视频部分）。
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"

namespace {

constexpr int kChannelCount = 5;

const gorc_channel_spec kChannels[kChannelCount] = {
    {0, "gorc-control", 1, -1}, {1, "gorc-input", 1, -1}, {2, "gorc-pointer", 0, 0},
    {3, "gorc-cursor", 0, 0},   {4, "gorc-aux", 1, -1},
};

struct Side {
    const char *name = "";
    gorc_peer *peer = nullptr;
    Side *other = nullptr;
    std::mutex mutex;
    std::condition_variable changed;
    int state = -1;
    int path = -1;
    bool open[kChannelCount] = {};
    int received[kChannelCount] = {};
    int wrongMessages = 0;
    int candidates = 0;
    int candidateErrors = 0;

    template <typename Update>
    void update(Update body) {
        {
            std::lock_guard<std::mutex> lock(mutex);
            body();
        }
        changed.notify_all();
    }

    bool waitFor(const std::function<bool()> &predicate, int timeoutMs) {
        std::unique_lock<std::mutex> lock(mutex);
        return changed.wait_for(lock, std::chrono::milliseconds(timeoutMs), predicate);
    }
};

std::atomic<int> unredacted{0};

// 粗略检查：出现形如 "192.168.1." 的三段数字前缀，说明第三段没有被打码。
bool hasThreeOctets(const char *message) {
    int dots = 0;
    int digits = 0;
    for (const char *p = message; *p != '\0'; ++p) {
        if (*p >= '0' && *p <= '9') {
            ++digits;
        } else if (*p == '.' && digits > 0) {
            if (++dots == 3) return true;
            digits = 0;
        } else {
            dots = 0;
            digits = 0;
        }
    }
    return false;
}

void onLog(int, const char *tag, const char *message, void *) {
    // GORC_TEST_VERBOSE=1 时打印引擎日志，排查用。
    if (std::getenv("GORC_TEST_VERBOSE") != nullptr) std::printf("[%s] %s\n", tag, message);
    if (hasThreeOctets(message)) {
        std::fprintf(stderr, "日志里有未打码的地址：[%s] %s\n", tag, message);
        ++unredacted;
    }
}

int channelIndex(int id) {
    for (int i = 0; i < kChannelCount; ++i) {
        if (kChannels[i].id == id) return i;
    }
    return -1;
}

std::string messageFor(const Side &sender, int id) { return std::string(sender.name) + "-" + std::to_string(id); }

void onLocalCandidate(void *user, const char *candidate, const char *mid) {
    auto *side = static_cast<Side *>(user);
    // 直接交给对方：此时对方可能还没有远端描述，引擎应暂存而不是报错。
    const int result = gorc_peer_add_remote_candidate(side->other->peer, candidate, mid);
    side->update([&] {
        ++side->candidates;
        if (result != GORC_OK) ++side->candidateErrors;
    });
}

void onStateChanged(void *user, int state) {
    auto *side = static_cast<Side *>(user);
    side->update([&] { side->state = state; });
}

void onPathChanged(void *user, int path) {
    auto *side = static_cast<Side *>(user);
    side->update([&] { side->path = path; });
}

void onChannelOpen(void *user, int id) {
    auto *side = static_cast<Side *>(user);
    side->update([&] {
        const int index = channelIndex(id);
        if (index >= 0) side->open[index] = true;
    });
}

void onChannelClosed(void *, int) {}

// 期望内容："<发送方>-<通道 id>"；控制通道是文本，其余是二进制。
void onChannelMessage(void *user, int id, const uint8_t *data, size_t length, int binary) {
    auto *side = static_cast<Side *>(user);
    const std::string expected = messageFor(*side->other, id);
    const int index = channelIndex(id);
    const bool matches = index >= 0 && std::string(reinterpret_cast<const char *>(data), length) == expected &&
                         binary == (id == 0 ? 0 : 1);
    side->update([&] {
        if (matches) {
            ++side->received[index];
        } else {
            ++side->wrongMessages;
        }
    });
}

const gorc_peer_callbacks kCallbacks = {
    onLocalCandidate, onStateChanged, onPathChanged, onChannelOpen, onChannelClosed, onChannelMessage,
};

int createSide(Side &side, const char *name, int role) {
    side.name = name;
    gorc_peer_config config{};
    config.role = role;
    config.ice_transport_policy = GORC_ICE_POLICY_ALL;
    config.channels = kChannels;
    config.channel_count = kChannelCount;
    // 只用回环地址：本机有 TUN 代理时主机候选互不相通，测试结果不应受本机网络影响。
    config.bind_address = "127.0.0.1";
    return gorc_peer_create(&config, &kCallbacks, &side, &side.peer);
}

// 取 SDP 中 a=fingerprint: 之后的值（"sha-256 AB:…"）。
std::string sdpFingerprint(const std::string &sdp) {
    const std::string key = "a=fingerprint:";
    const size_t start = sdp.find(key);
    if (start == std::string::npos) return {};
    const size_t end = sdp.find_first_of("\r\n", start);
    return sdp.substr(start + key.size(), end - start - key.size());
}

bool checkFingerprint(Side &side, const std::string &remoteSdp) {
    const std::string expected = sdpFingerprint(remoteSdp);
    char *actual = nullptr;
    const int result = gorc_peer_remote_fingerprint(side.peer, &actual);
    const bool matches = !expected.empty() && result == GORC_OK && actual != nullptr && expected == actual;
    if (!matches) std::fprintf(stderr, "%s：对端指纹不一致（%d）\n", side.name, result);
    gorc_free(actual);
    return matches;
}

bool sendAll(Side &side) {
    for (const auto &channel : kChannels) {
        const std::string message = messageFor(side, channel.id);
        const int result = gorc_channel_send(side.peer, channel.id, reinterpret_cast<const uint8_t *>(message.data()),
                                             message.size(), channel.id == 0 ? 0 : 1);
        if (result != GORC_OK) {
            std::fprintf(stderr, "%s：通道 %d 发送失败（%d）\n", side.name, channel.id, result);
            return false;
        }
    }
    return true;
}

enum class VideoResult { Passed, Failed, Skipped };

/** 一定不存在的显示器 id。 */
constexpr int64_t kMissingDisplay = 0x7FFFFFFF;

// 显示器枚举（docs/04 §7）：不支持的平台返回 NOT_SUPPORTED；支持时尺寸有效、至多一块主显示器且排在最前。
// CI 的虚拟机可能没有显示器，数量为 0 也算通过。
bool testDisplays() {
    size_t count = 0;
    const int result = gorc_display_list(nullptr, 0, &count);
    if (result == GORC_ERR_NOT_SUPPORTED) {
        std::printf("显示器枚举：本平台不支持，跳过\n");
        return true;
    }
    if (result != GORC_OK) {
        std::fprintf(stderr, "枚举显示器失败：%d\n", result);
        return false;
    }
    std::vector<gorc_display_info> displays(count);
    size_t written = 0;
    if (count > 0 && gorc_display_list(displays.data(), displays.size(), &written) != GORC_OK) {
        std::fprintf(stderr, "第二次枚举显示器失败\n");
        return false;
    }
    int primaries = 0;
    for (size_t i = 0; i < displays.size() && i < written; ++i) {
        const gorc_display_info &display = displays[i];
        std::printf("显示器 %zu：%d×%d @%d Hz，缩放 %d%%%s\n", i, display.width, display.height, display.refresh_rate,
                    display.scale_percent, display.primary ? "，主显示器" : "");
        if (display.width <= 0 || display.height <= 0 || display.refresh_rate <= 0 || display.scale_percent <= 0 ||
            display.name[GORC_DISPLAY_NAME_LENGTH - 1] != '\0') {
            std::fprintf(stderr, "显示器信息不对\n");
            return false;
        }
        if (display.primary != 0 && primaries++ == 0 && i != 0) {
            std::fprintf(stderr, "主显示器应排在最前\n");
            return false;
        }
    }
    if (primaries > 1) {
        std::fprintf(stderr, "不应有多块主显示器\n");
        return false;
    }
    // 输入映射：主显示器总能设置；不存在的显示器返回 NOT_FOUND。不支持输入注入的平台返回 NOT_SUPPORTED。
    const int input = gorc_input_set_display(0);
    if (input != GORC_OK && input != GORC_ERR_NOT_SUPPORTED) {
        std::fprintf(stderr, "设置输入显示器失败：%d\n", input);
        return false;
    }
    if (input == GORC_OK && gorc_input_set_display(kMissingDisplay) != GORC_ERR_NOT_FOUND) {
        std::fprintf(stderr, "不存在的显示器应返回 GORC_ERR_NOT_FOUND\n");
        return false;
    }
    // 输入是否受阻：结果取决于这台机器此刻的前台窗口，只检查它说得出来。
    const int obstacle = gorc_input_obstacle();
    std::printf("输入受阻的原因：%d\n", obstacle);
    if (input == GORC_ERR_NOT_SUPPORTED ? obstacle != GORC_ERR_NOT_SUPPORTED
                                        : obstacle < GORC_INPUT_OBSTACLE_NONE || obstacle > GORC_INPUT_OBSTACLE_UNRESPONSIVE) {
        std::fprintf(stderr, "输入受阻的原因不在范围内\n");
        return false;
    }
    return true;
}

// 光标读取（docs/04 §7 光标分离）：不支持的平台返回 NOT_SUPPORTED；支持时坐标在范围内，不存在的显示器返回 NOT_FOUND。
// 形状在主线程上读取，ctest 的主线程没有运行循环，编号保持 0；不在缓存里的编号取不到。
bool testCursor() {
    gorc_cursor_state state{};
    const int result = gorc_cursor_get_state(0, &state);
    if (result == GORC_ERR_NOT_SUPPORTED) {
        std::printf("光标读取：本平台不支持，跳过\n");
        return true;
    }
    // CI 的虚拟机可能没有显示器：主显示器也找不到时跳过。
    if (result == GORC_ERR_NOT_FOUND) {
        std::printf("光标读取：没有显示器，跳过\n");
        return true;
    }
    if (result != GORC_OK || state.x < 0 || state.x > 65535 || state.y < 0 || state.y > 65535) {
        std::fprintf(stderr, "读取光标失败：%d（%d, %d）\n", result, state.x, state.y);
        return false;
    }
    std::printf("光标：(%d, %d)%s，形状 %08x\n", state.x, state.y, state.visible ? "" : "，不可见", state.shape_id);
    if (gorc_cursor_get_state(kMissingDisplay, &state) != GORC_ERR_NOT_FOUND) {
        std::fprintf(stderr, "不存在的显示器应返回 GORC_ERR_NOT_FOUND\n");
        return false;
    }
    size_t length = 0;
    if (gorc_cursor_copy_shape(0x12345678u, nullptr, 0, &length) != GORC_ERR_NOT_FOUND ||
        gorc_cursor_get_state(0, nullptr) != GORC_ERR_INVALID_ARGUMENT) {
        std::fprintf(stderr, "光标参数检查不对\n");
        return false;
    }
    return true;
}

// 推流中调整参数（画质档位，docs/04 §3）：状态先反映新的目标，缩小尺寸后主控端解出新尺寸的画面（新编码器带新 SPS）。
VideoResult testRetarget(Side &controller, Side &controlled) {
    gorc_video_sender_state state{};
    if (gorc_video_sender_get_state(controller.peer, &state) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "主控端没有推流，读取推流状态应返回 GORC_ERR_INVALID_STATE\n");
        return VideoResult::Failed;
    }
    if (gorc_video_sender_get_state(controlled.peer, &state) != GORC_OK || state.source_width != 1920 ||
        state.source_height != 1080 || state.refresh_rate <= 0 || state.width != 640 || state.height != 360 ||
        state.fps != 30 || state.bitrate_kbps != 2000) {
        std::fprintf(stderr, "推流状态不对：源 %d×%d @%d，编码 %d×%d，%d fps，%d kbps\n", state.source_width,
                     state.source_height, state.refresh_rate, state.width, state.height, state.fps, state.bitrate_kbps);
        return VideoResult::Failed;
    }
    // 只改码率：尺寸不变；再改长边，帧率保持（参数 0 表示不变）。
    if (gorc_video_sender_set_target(controlled.peer, 0, 0, 1500) != GORC_OK ||
        gorc_video_sender_set_target(controlled.peer, 320, 0, 0) != GORC_OK) {
        std::fprintf(stderr, "调整推流参数失败\n");
        return VideoResult::Failed;
    }
    gorc_video_stats received{};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (std::chrono::steady_clock::now() < deadline) {
        gorc_video_get_stats(controller.peer, &received);
        if (received.width == 320 && received.height == 180) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    gorc_video_sender_get_state(controlled.peer, &state);
    std::printf("调整后：解码 %d×%d；推流状态 %d×%d，%d fps，%d kbps\n", received.width, received.height, state.width,
                state.height, state.fps, state.bitrate_kbps);
    if (received.width != 320 || received.height != 180) {
        std::fprintf(stderr, "10 秒内没有解出新尺寸的画面\n");
        return VideoResult::Failed;
    }
    if (state.width != 320 || state.height != 180 || state.fps != 30 || state.bitrate_kbps != 1500) {
        std::fprintf(stderr, "调整后的推流状态不对\n");
        return VideoResult::Failed;
    }
    return VideoResult::Passed;
}

VideoResult testVideo(Side &controller, Side &controlled) {
    gorc_video_sender_config config{};
    config.source = GORC_VIDEO_SOURCE_TEST_PATTERN;
    config.max_long_side = 640;
    config.fps = 30;
    config.bitrate_kbps = 2000;
    if (gorc_video_sender_start(controller.peer, &config) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "主控端不应能推流\n");
        return VideoResult::Failed;
    }
    int result = gorc_video_receiver_start(controller.peer, nullptr);
    if (result == GORC_ERR_NOT_SUPPORTED) return VideoResult::Skipped;
    if (result != GORC_OK) {
        std::fprintf(stderr, "开始视频接收失败：%d\n", result);
        return VideoResult::Failed;
    }
    result = gorc_video_sender_start(controlled.peer, &config);
    if (result != GORC_OK) {
        std::fprintf(stderr, "开始视频发送失败：%d\n", result);
        return VideoResult::Failed;
    }
    gorc_video_stats received{};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (std::chrono::steady_clock::now() < deadline) {
        gorc_video_get_stats(controller.peer, &received);
        if (received.frames_decoded >= 15) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    gorc_video_stats sent{};
    gorc_video_get_stats(controlled.peer, &sent);
    std::printf("视频：发送 %llu 帧（关键帧 %llu），接收 %llu 帧，解码 %llu 帧，丢弃 %llu 帧，%d×%d\n",
                static_cast<unsigned long long>(sent.frames_sent), static_cast<unsigned long long>(sent.keyframes_sent),
                static_cast<unsigned long long>(received.frames_received),
                static_cast<unsigned long long>(received.frames_decoded),
                static_cast<unsigned long long>(received.frames_dropped), received.width, received.height);
    if (received.frames_decoded < 15) {
        std::fprintf(stderr, "10 秒内没有解码出 15 帧\n");
        return VideoResult::Failed;
    }
    if (received.width != 640 || received.height != 360 || sent.keyframes_sent < 1) {
        std::fprintf(stderr, "视频参数不对\n");
        return VideoResult::Failed;
    }
    // 编解码细节：本机的编码器、解码器都要说得出名称；编码耗时是同一个时钟的差，不会为负，也不会到秒级。
    gorc_video_details encoding{};
    gorc_video_details decoding{};
    gorc_video_get_details(controlled.peer, &encoding);
    gorc_video_get_details(controller.peer, &decoding);
    const char *kinds[] = {"未知", "硬件", "软件"};
    std::printf("编码器：%s（%s，%d µs），解码器：%s（%s），收到 %llu 字节\n", encoding.encoder_name, kinds[encoding.encoder_kind],
                encoding.encoder_us, decoding.decoder_name, kinds[decoding.decoder_kind],
                static_cast<unsigned long long>(decoding.bytes_received));
    if (encoding.encoder_name[0] == '\0' || decoding.decoder_name[0] == '\0' || encoding.encoder_us <= 0 ||
        encoding.encoder_us > 1000000 || decoding.bytes_received == 0 || decoding.encoder_name[0] != '\0') {
        std::fprintf(stderr, "编解码细节不对\n");
        return VideoResult::Failed;
    }
    // 延迟统计（docs/04 §11）：同一进程里两端时钟相同（偏差为 0），“呈现 − 采集”就是端到端延迟，应在 0–2 秒之间。
    gorc_video_latency latency{};
    const int64_t before = gorc_clock_now_us();
    if (gorc_video_get_latency(controller.peer, &latency) != GORC_OK || latency.samples <= 0 || latency.p50_us < 0 ||
        latency.p95_us < latency.p50_us || latency.p95_us > 2000000 || gorc_clock_now_us() < before) {
        std::fprintf(stderr, "延迟统计不对：%d 个样本，P50 %lld µs，P95 %lld µs\n", latency.samples,
                     static_cast<long long>(latency.p50_us), static_cast<long long>(latency.p95_us));
        return VideoResult::Failed;
    }
    std::printf("采集到呈现：%d 帧，P50 %.1f ms，P95 %.1f ms\n", latency.samples, latency.p50_us / 1000.0,
                latency.p95_us / 1000.0);
    // 合成画面只有一块“显示器”：选主显示器可以，选不存在的返回 NOT_FOUND；主控端没有推流。
    if (gorc_video_sender_select_display(controlled.peer, 0) != GORC_OK ||
        gorc_video_sender_select_display(controlled.peer, kMissingDisplay) != GORC_ERR_NOT_FOUND ||
        gorc_video_sender_select_display(controller.peer, 0) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "切换采集的显示器结果不对\n");
        return VideoResult::Failed;
    }
    // 切换画面里的光标：推流中可以，主控端没有推流（合成画面没有光标，只检查调用）。
    if (gorc_video_sender_show_cursor(controlled.peer, 0) != GORC_OK ||
        gorc_video_sender_show_cursor(controller.peer, 0) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "切换画面里的光标结果不对\n");
        return VideoResult::Failed;
    }
    const VideoResult retarget = testRetarget(controller, controlled);
    gorc_video_sender_stop(controlled.peer);
    gorc_video_receiver_stop(controller.peer);
    if (gorc_video_sender_set_target(controlled.peer, 320, 0, 0) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "停止推流后调整参数应返回 GORC_ERR_INVALID_STATE\n");
        return VideoResult::Failed;
    }
    return retarget;
}

int run() {
    Side controller;
    Side controlled;
    controller.other = &controlled;
    controlled.other = &controller;
    if (createSide(controller, "c", GORC_PEER_ROLE_CONTROLLER) != GORC_OK ||
        createSide(controlled, "s", GORC_PEER_ROLE_CONTROLLED) != GORC_OK) {
        std::fprintf(stderr, "创建对端连接失败\n");
        return 1;
    }
    char *offerText = nullptr;
    char *answerText = nullptr;
    if (gorc_peer_create_offer(controlled.peer, &offerText) != GORC_ERR_INVALID_STATE) {
        std::fprintf(stderr, "被控端不应能生成 offer\n");
        return 1;
    }
    if (gorc_peer_create_offer(controller.peer, &offerText) != GORC_OK) {
        std::fprintf(stderr, "生成 offer 失败\n");
        return 1;
    }
    const std::string offer = offerText;
    gorc_free(offerText);
    if (offer.find("m=video") == std::string::npos || offer.find("H264/90000") == std::string::npos ||
        offer.find("a=recvonly") == std::string::npos) {
        std::fprintf(stderr, "offer 不对\n");
        return 1;
    }
    // 让主控端的候选先到被控端：它们此时只能被暂存。
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    if (gorc_peer_create_answer(controlled.peer, offer.c_str(), &answerText) != GORC_OK) {
        std::fprintf(stderr, "生成 answer 失败\n");
        return 1;
    }
    const std::string answer = answerText;
    gorc_free(answerText);
    if (answer.find("a=sendonly") == std::string::npos || answer.find("a=ssrc:") == std::string::npos) {
        std::fprintf(stderr, "answer 不对\n");
        return 1;
    }
    // 延迟统计的 abs-capture-time 扩展（docs/04 §9）：offer 提出，answer 沿用同一个 id。
    if (offer.find("abs-capture-time") == std::string::npos || answer.find("abs-capture-time") == std::string::npos) {
        std::fprintf(stderr, "offer/answer 缺少 abs-capture-time 扩展（offer %d，answer %d）\n",
                     offer.find("abs-capture-time") != std::string::npos, answer.find("abs-capture-time") != std::string::npos);
        return 1;
    }
    if (gorc_peer_set_remote_answer(controller.peer, answer.c_str()) != GORC_OK) {
        std::fprintf(stderr, "设置 answer 失败\n");
        return 1;
    }

    auto connected = [](Side &side) { return [&side] { return side.state == GORC_PEER_STATE_CONNECTED; }; };
    if (!controller.waitFor(connected(controller), 15000) || !controlled.waitFor(connected(controlled), 15000)) {
        std::fprintf(stderr, "15 秒内没有连上（主控端 %d，被控端 %d）\n", controller.state, controlled.state);
        return 1;
    }
    // 远端候选晚于连通性检查到达时，先报 P2P（prflx），候选到达后应改报局域网直连。
    auto lanDirect = [](Side &side) { return [&side] { return side.path == GORC_PATH_LAN_DIRECT; }; };
    if (!controller.waitFor(lanDirect(controller), 5000) || !controlled.waitFor(lanDirect(controlled), 5000) ||
        controller.candidateErrors > 0 || controlled.candidateErrors > 0 || controller.candidates == 0) {
        std::fprintf(stderr, "链路或候选不对（链路 %d，候选 %d，错误 %d/%d）\n", controller.path, controller.candidates,
                     controller.candidateErrors, controlled.candidateErrors);
        return 1;
    }
    auto allOpen = [](Side &side) {
        return [&side] {
            for (bool open : side.open) {
                if (!open) return false;
            }
            return true;
        };
    };
    if (!controller.waitFor(allOpen(controller), 10000) || !controlled.waitFor(allOpen(controlled), 10000)) {
        std::fprintf(stderr, "数据通道没有全部打开\n");
        return 1;
    }
    if (!checkFingerprint(controller, answer) || !checkFingerprint(controlled, offer)) return 1;
    if (!sendAll(controller) || !sendAll(controlled)) return 1;
    auto allReceived = [](Side &side) {
        return [&side] {
            for (int count : side.received) {
                if (count < 1) return false;
            }
            return true;
        };
    };
    if (!controller.waitFor(allReceived(controller), 10000) || !controlled.waitFor(allReceived(controlled), 10000)) {
        std::fprintf(stderr, "数据通道消息没有全部收到\n");
        return 1;
    }
    if (controller.wrongMessages > 0 || controlled.wrongMessages > 0) {
        std::fprintf(stderr, "收到了内容不对的消息\n");
        return 1;
    }

    if (!testDisplays()) return 1;
    if (!testCursor()) return 1;
    const VideoResult video = testVideo(controller, controlled);
    gorc_peer_destroy(controller.peer);
    gorc_peer_destroy(controlled.peer);
    if (video == VideoResult::Failed) return 1;
    std::printf("peer_test：通过（数据通道 %d 条双向收发%s）\n", kChannelCount,
                video == VideoResult::Skipped ? "；本平台不支持视频，已跳过" : "；视频编码、传输与解码正常");
    return 0;
}

}  // namespace

int main() {
    gorc_set_log_callback(onLog, nullptr, GORC_LOG_DEBUG);
    const int result = run();
    gorc_set_log_callback(nullptr, nullptr, GORC_LOG_INFO);
    if (result == 0 && unredacted.load() > 0) {
        std::fprintf(stderr, "日志里有 %d 条未打码的地址\n", unredacted.load());
        return 1;
    }
    return result;
}
