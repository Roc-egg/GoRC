// 丢包与乱序下的视频（docs/04 §6、§12.2）：两个对端之间插一个本机 UDP 代理，按固定的随机序列丢弃、延后被控端发往主控端的
// 视频包，检查主控端靠重传补齐，而不是每丢一个包就停下来等关键帧。
//
// 代理给两端各一个套接字：把对方的候选端口换成代理的端口，ICE 照常连通，两端都以为在直连。
// 只在有平台编码器、能用 POSIX 套接字的主机（macOS）上有意义；没有视频实现时跳过。
#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <queue>
#include <random>
#include <string>
#include <thread>
#include <vector>

#include "gorc/engine.h"

namespace {

using Clock = std::chrono::steady_clock;

/** 网络损伤参数；只作用于被控端 → 主控端的视频包，握手、数据通道与反馈不受影响。 */
struct Impairment {
    double loss = 0;            // 丢弃概率
    double reorder = 0;         // 额外延后 reorderDelay 的概率
    int delayMs = 10;           // 单程延迟（两个方向）
    int reorderDelayMs = 25;    // 超过一帧的间隔：合成画面多数帧只有一个包，要跨帧才算乱序
    int burstEveryMs = 0;       // 每隔多久连续丢 burstMs 毫秒；0 为不丢
    int burstMs = 0;
};

/** SRTP 只加密负载：包头里版本为 2、负载类型在动态范围（96–127）的是视频包，不是 RTCP、DTLS、STUN。 */
bool isVideoPacket(const char *data, ssize_t size) {
    if (size < 12) return false;
    const auto first = static_cast<uint8_t>(data[0]);
    const int payloadType = static_cast<uint8_t>(data[1]) & 0x7F;
    return (first >> 6) == 2 && payloadType >= 96;
}

class LossyProxy {
public:
    explicit LossyProxy(const Impairment &impairment) : impairment_(impairment) {
        controllerSide_ = open(controllerSidePort_);
        controlledSide_ = open(controlledSidePort_);
        thread_ = std::thread([this] { run(); });
    }
    ~LossyProxy() {
        stopped_.store(true);
        thread_.join();
        ::close(controllerSide_);
        ::close(controlledSide_);
    }

    /** 主控端看到的“被控端端口”，与被控端看到的“主控端端口”。 */
    int portForController() const { return controllerSidePort_; }
    int portForControlled() const { return controlledSidePort_; }
    void setControllerPort(int port) { controllerPort_.store(port); }
    void setControlledPort(int port) { controlledPort_.store(port); }
    /** 连上之后才开始损伤，否则测的是握手的重试。 */
    void enable() {
        enabledAt_ = Clock::now();
        enabled_.store(true);
    }
    int dropped() const { return dropped_.load(); }
    int forwarded() const { return forwarded_.load(); }

private:
    struct Pending {
        Clock::time_point at;
        uint64_t order;
        bool toController;
        std::vector<char> data;
        bool operator<(const Pending &other) const { return at != other.at ? at > other.at : order > other.order; }
    };

    static int open(int &port) {
        const int fd = ::socket(AF_INET, SOCK_DGRAM, 0);
        int size = 4 * 1024 * 1024;
        ::setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &size, sizeof(size));
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        ::bind(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address));
        socklen_t length = sizeof(address);
        ::getsockname(fd, reinterpret_cast<sockaddr *>(&address), &length);
        port = ntohs(address.sin_port);
        return fd;
    }

    void receive(int fd, bool toController) {
        char buffer[2048];
        while (true) {
            const ssize_t size = ::recv(fd, buffer, sizeof(buffer), MSG_DONTWAIT);
            if (size <= 0) return;
            const auto now = Clock::now();
            auto at = now + std::chrono::milliseconds(impairment_.delayMs);
            if (toController && enabled_.load() && isVideoPacket(buffer, size)) {
                if (inBurst(now) || chance(impairment_.loss)) {
                    dropped_.fetch_add(1);
                    continue;
                }
                forwarded_.fetch_add(1);
                if (chance(impairment_.reorder)) at += std::chrono::milliseconds(impairment_.reorderDelayMs);
            }
            pending_.push(Pending{at, ++order_, toController, std::vector<char>(buffer, buffer + size)});
        }
    }

    bool inBurst(Clock::time_point now) const {
        if (impairment_.burstEveryMs <= 0) return false;
        const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(now - enabledAt_).count();
        return elapsed % impairment_.burstEveryMs >= impairment_.burstEveryMs - impairment_.burstMs;
    }

    bool chance(double probability) { return std::uniform_real_distribution<double>(0, 1)(random_) < probability; }

    void run() {
        pollfd fds[2] = {{controllerSide_, POLLIN, 0}, {controlledSide_, POLLIN, 0}};
        while (!stopped_.load()) {
            ::poll(fds, 2, 1);
            receive(controllerSide_, false);
            receive(controlledSide_, true);
            const auto now = Clock::now();
            while (!pending_.empty() && pending_.top().at <= now) {
                const Pending &packet = pending_.top();
                sockaddr_in target{};
                target.sin_family = AF_INET;
                target.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                target.sin_port = htons(static_cast<uint16_t>(packet.toController ? controllerPort_.load() : controlledPort_.load()));
                ::sendto(packet.toController ? controllerSide_ : controlledSide_, packet.data.data(), packet.data.size(), 0,
                         reinterpret_cast<sockaddr *>(&target), sizeof(target));
                pending_.pop();
            }
        }
    }

    const Impairment impairment_;
    int controllerSide_ = -1;
    int controlledSide_ = -1;
    int controllerSidePort_ = 0;
    int controlledSidePort_ = 0;
    std::atomic<int> controllerPort_{0};
    std::atomic<int> controlledPort_{0};
    std::atomic<bool> enabled_{false};
    std::atomic<bool> stopped_{false};
    std::atomic<int> dropped_{0};
    std::atomic<int> forwarded_{0};
    Clock::time_point enabledAt_{};
    std::priority_queue<Pending> pending_;
    uint64_t order_ = 0;
    std::mt19937 random_{20261222};
    std::thread thread_;
};

struct Side {
    gorc_peer *peer = nullptr;
    Side *other = nullptr;
    LossyProxy *proxy = nullptr;
    bool controller = false;
    std::mutex mutex;
    std::condition_variable changed;
    int state = -1;
};

/** 候选行的第 6 个字段是端口：记下真实端口，换成代理的端口交给对方。 */
void onLocalCandidate(void *user, const char *candidate, const char *mid) {
    auto *side = static_cast<Side *>(user);
    std::string line = candidate;
    size_t start = 0;
    for (int field = 0; field < 5; ++field) {
        start = line.find(' ', start);
        if (start == std::string::npos) return;
        ++start;
    }
    const size_t end = line.find(' ', start);
    const int port = std::atoi(line.substr(start, end - start).c_str());
    if (side->controller) {
        side->proxy->setControllerPort(port);
        line.replace(start, end - start, std::to_string(side->proxy->portForControlled()));
    } else {
        side->proxy->setControlledPort(port);
        line.replace(start, end - start, std::to_string(side->proxy->portForController()));
    }
    gorc_peer_add_remote_candidate(side->other->peer, line.c_str(), mid);
}

void onStateChanged(void *user, int state) {
    auto *side = static_cast<Side *>(user);
    {
        std::lock_guard<std::mutex> lock(side->mutex);
        side->state = state;
    }
    side->changed.notify_all();
}

bool create(Side &side, int role) {
    static const gorc_channel_spec channels[] = {{0, "gorc-control", 1, -1}};
    gorc_peer_config config{};
    config.role = role;
    config.channels = channels;
    config.channel_count = 1;
    config.bind_address = "127.0.0.1";
    gorc_peer_callbacks callbacks{};
    callbacks.on_local_candidate = onLocalCandidate;
    callbacks.on_state_changed = onStateChanged;
    return gorc_peer_create(&config, &callbacks, &side, &side.peer) == GORC_OK;
}

bool waitConnected(Side &side) {
    std::unique_lock<std::mutex> lock(side.mutex);
    return side.changed.wait_for(lock, std::chrono::seconds(15), [&] { return side.state == GORC_PEER_STATE_CONNECTED; });
}

/** SDP 里可能已经带着收集到的候选（真实端口）：去掉，只让代理的端口可用。 */
std::string withoutCandidates(const char *sdp) {
    std::string out;
    const std::string text = sdp;
    for (size_t start = 0; start < text.size();) {
        size_t end = text.find('\n', start);
        end = end == std::string::npos ? text.size() : end + 1;
        const std::string line = text.substr(start, end - start);
        if (line.rfind("a=candidate:", 0) != 0 && line.rfind("a=end-of-candidates", 0) != 0) out += line;
        start = end;
    }
    return out;
}

struct Outcome {
    bool supported = true;
    bool connected = false;
    uint64_t sent = 0;
    uint64_t decoded = 0;
    uint64_t keyframes = 0;
    int longestStallMs = 0;
    int dropped = 0;
    int forwarded = 0;
    double p95Ms = 0;
};

/** 连上后先稳定 1 秒，再在损伤下跑 [seconds] 秒。 */
Outcome runScenario(const Impairment &impairment, int seconds) {
    Outcome outcome;
    LossyProxy proxy(impairment);
    Side controller;
    Side controlled;
    controller.controller = true;
    controller.other = &controlled;
    controlled.other = &controller;
    controller.proxy = &proxy;
    controlled.proxy = &proxy;
    if (!create(controller, GORC_PEER_ROLE_CONTROLLER) || !create(controlled, GORC_PEER_ROLE_CONTROLLED)) return outcome;
    char *offer = nullptr;
    char *answer = nullptr;
    const bool negotiated = gorc_peer_create_offer(controller.peer, &offer) == GORC_OK &&
                            gorc_peer_create_answer(controlled.peer, withoutCandidates(offer).c_str(), &answer) == GORC_OK &&
                            gorc_peer_set_remote_answer(controller.peer, withoutCandidates(answer).c_str()) == GORC_OK;
    gorc_free(offer);
    gorc_free(answer);
    if (negotiated && waitConnected(controller) && waitConnected(controlled)) {
        outcome.connected = true;
        gorc_video_sender_config config{};
        config.source = GORC_VIDEO_SOURCE_TEST_PATTERN;
        config.max_long_side = 1280;
        config.fps = 60;
        config.bitrate_kbps = 8000;
        if (gorc_video_receiver_start(controller.peer, nullptr) == GORC_ERR_NOT_SUPPORTED ||
            gorc_video_sender_start(controlled.peer, &config) != GORC_OK) {
            outcome.supported = false;
        } else {
            std::this_thread::sleep_for(std::chrono::seconds(1));
            gorc_video_stats sentBefore{};
            gorc_video_stats receivedBefore{};
            gorc_video_get_stats(controlled.peer, &sentBefore);
            gorc_video_get_stats(controller.peer, &receivedBefore);
            proxy.enable();
            const auto end = Clock::now() + std::chrono::seconds(seconds);
            auto lastProgress = Clock::now();
            uint64_t lastDecoded = receivedBefore.frames_decoded;
            gorc_video_stats received{};
            while (Clock::now() < end) {
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
                gorc_video_get_stats(controller.peer, &received);
                const auto now = Clock::now();
                if (received.frames_decoded != lastDecoded) {
                    const int stall = static_cast<int>(std::chrono::duration_cast<std::chrono::milliseconds>(now - lastProgress).count());
                    if (stall > outcome.longestStallMs) outcome.longestStallMs = stall;
                    lastDecoded = received.frames_decoded;
                    lastProgress = now;
                }
            }
            gorc_video_latency latency{};
            gorc_video_get_latency(controller.peer, &latency);
            gorc_video_stats sent{};
            gorc_video_get_stats(controlled.peer, &sent);
            outcome.sent = sent.frames_sent - sentBefore.frames_sent;
            outcome.keyframes = sent.keyframes_sent - sentBefore.keyframes_sent;
            outcome.decoded = received.frames_decoded - receivedBefore.frames_decoded;
            outcome.p95Ms = latency.p95_us / 1000.0;
            outcome.dropped = proxy.dropped();
            outcome.forwarded = proxy.forwarded();
        }
    }
    gorc_peer_destroy(controller.peer);
    gorc_peer_destroy(controlled.peer);
    return outcome;
}

void print(const char *name, const Outcome &o) {
    std::printf("%s：发送 %llu 帧，解码 %llu 帧（%.1f%%），额外关键帧 %llu，最长停顿 %d ms，延迟 P95 %.0f ms；丢包 %d / %d\n", name,
                static_cast<unsigned long long>(o.sent), static_cast<unsigned long long>(o.decoded),
                o.sent == 0 ? 0.0 : 100.0 * static_cast<double>(o.decoded) / static_cast<double>(o.sent),
                static_cast<unsigned long long>(o.keyframes), o.longestStallMs, o.p95Ms, o.dropped, o.dropped + o.forwarded);
}

/**
 * 通过标准：整帧丢失时解码器不会报错，只会拿缺了参考的数据继续解出花屏，所以“没有解码的帧”必须几乎为零（全部靠重传补齐），
 * 或者伴随关键帧请求。[maxMissing] 含结束时还在路上的一两帧。时间阈值放得较宽，只用来发现“停住不动”。
 */
bool check(const char *name, const Outcome &o, int maxMissing, uint64_t maxKeyframes, int maxStallMs) {
    print(name, o);
    if (!o.connected || o.sent == 0 || o.forwarded == 0) {
        std::fprintf(stderr, "%s：没有连上、没有画面，或视频没有经过代理\n", name);
        return false;
    }
    const int missing = static_cast<int>(o.sent) - static_cast<int>(o.decoded);
    // 机器很慢（CI 虚拟机）时重传可能赶不上截止时间：改为请求关键帧接上也算对，但不能是少了帧却没有关键帧。
    const bool repaired = missing <= maxMissing;
    const bool resumed = o.keyframes > 0 && missing * 10 <= static_cast<int>(o.sent);
    if ((repaired || resumed) && o.keyframes <= maxKeyframes && o.longestStallMs <= maxStallMs) return true;
    std::fprintf(stderr, "%s：未达标（少解 %d 帧；要求 ≤ %d 帧、额外关键帧 ≤ %llu、停顿 ≤ %d ms）\n", name, missing, maxMissing,
                 static_cast<unsigned long long>(maxKeyframes), maxStallMs);
    return false;
}

}  // namespace

int main() {
    Impairment clean;
    const Outcome baseline = runScenario(clean, 2);
    if (!baseline.supported) {
        std::printf("loss_test：本平台不支持视频，已跳过\n");
        return 77;
    }
    bool passed = check("无损伤", baseline, 3, 0, 500);

    Impairment reorder;
    reorder.reorder = 0.02;
    passed = check("乱序 2%", runScenario(reorder, 4), 3, 1, 500) && passed;

    Impairment loss;
    loss.loss = 0.02;
    loss.reorder = 0.01;
    passed = check("丢包 2%", runScenario(loss, 5), 3, 2, 500) && passed;

    // docs/04 §12.2 的“突发丢包”：连续丢 200 ms，1 秒内恢复。
    Impairment burst;
    burst.burstEveryMs = 2000;
    burst.burstMs = 200;
    passed = check("突发丢包", runScenario(burst, 7), 3, 6, 1000) && passed;
    return passed ? 0 : 1;
}
