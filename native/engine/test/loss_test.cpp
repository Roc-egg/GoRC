// 丢包、乱序与带宽受限下的视频（docs/04 §4、§6、§12.2）：两个对端之间插一个本机 UDP 代理，按固定的随机序列丢弃、延后被控端发往主控端的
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
#include <functional>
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
    std::function<int(double)> kbps;  // 瓶颈带宽随时间（秒）变化；空为不限
    int queueMs = 300;                // 瓶颈处的队列能排多久，超出丢弃
    int stallMs = 0;                  // 信道繁忙的 Wi-Fi：隔一会儿停一下（最长这么久），攒着的包随后一起放出来；0 为不停
    int stallGapMs = 60;              // 两次停顿之间最长隔多久
    int pauseEveryMs = 0;             // 固定每隔多久整条链路停住 pauseMs，随后放出攒着的包；0 为不停
    int pauseMs = 0;
    int queueBytes = 0;               // 瓶颈处的队列最多放多少字节，超出丢弃：手机的系统发送缓冲区就是这样；0 为只按 queueMs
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
                if (impairment_.kbps) {
                    // 瓶颈：前一个包发完才轮到下一个；排队太久的丢弃（路由器队列满）。
                    const double elapsed = std::chrono::duration<double>(now - enabledAt_).count();
                    if (impairment_.stallMs > 0 && now >= nextStall_) {
                        linkFree_ = std::max(now, linkFree_) + std::chrono::microseconds(static_cast<int64_t>(share() * impairment_.stallMs * 1000));
                        nextStall_ = linkFree_ + std::chrono::microseconds(static_cast<int64_t>(share() * impairment_.stallGapMs * 1000));
                    }
                    if (impairment_.pauseEveryMs > 0) {
                        const auto phase = std::chrono::duration_cast<std::chrono::milliseconds>(now - enabledAt_).count() % impairment_.pauseEveryMs;
                        const auto left = phase - (impairment_.pauseEveryMs - impairment_.pauseMs);
                        if (left >= 0) linkFree_ = std::max(linkFree_, now + std::chrono::milliseconds(impairment_.pauseMs - left));
                    }
                    while (!queued_.empty() && queued_.front().first <= now) {
                        queuedBytes_ -= queued_.front().second;
                        queued_.pop();
                    }
                    if (impairment_.queueBytes > 0 && queuedBytes_ + size > impairment_.queueBytes) {
                        dropped_.fetch_add(1);
                        continue;
                    }
                    const auto start = std::max(now, linkFree_);
                    if (start - now > std::chrono::milliseconds(impairment_.queueMs)) {
                        dropped_.fetch_add(1);
                        continue;
                    }
                    linkFree_ = start + std::chrono::microseconds(static_cast<int64_t>((size + 28) * 8000.0 / impairment_.kbps(elapsed)));
                    at = linkFree_ + std::chrono::milliseconds(impairment_.delayMs);
                    queued_.emplace(linkFree_, size);
                    queuedBytes_ += size;
                }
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

    double share() { return std::uniform_real_distribution<double>(0.1, 1)(random_); }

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
    Clock::time_point linkFree_{};
    Clock::time_point nextStall_{};
    std::queue<std::pair<Clock::time_point, ssize_t>> queued_;  // 还没离开瓶颈的包：离开的时刻与大小
    ssize_t queuedBytes_ = 0;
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

/**
 * 这台机器没有损伤时能跑多快，相对本机的 60 fps，最多为 1。GitHub 的 macOS 虚拟机没有硬件编码，只有二十几帧，
 * 解码帧数的门槛要按它折算；带宽与关键帧个数的门槛与机器无关。
 */
double machineSpeed = 1;

bool enoughFrames(uint64_t decoded, double expected) { return static_cast<double>(decoded) > expected * machineSpeed; }

/** 一段时间里的平均估计带宽、编码码率与端到端延迟。 */
struct Phase {
    double from;
    double to;
    double availableKbps = 0;
    double p95Ms = 0;
    double worstP95Ms = 0;
    uint64_t decoded = 0;
};

/**
 * 带宽受限的闭环：噪点画面让编码器用满目标码率，测试代替画质控制器，每 200 ms 把码率设为估计带宽的九成（封顶 capKbps），
 * 带宽低时降分辨率与帧率。
 */
bool runBandwidth(const Impairment &impairment, double seconds, int capKbps, std::vector<Phase> &phases, uint64_t &keyframes, int *dropped = nullptr) {
    LossyProxy proxy(impairment);
    Side controller;
    Side controlled;
    controller.controller = true;
    controller.other = &controlled;
    controlled.other = &controller;
    controller.proxy = &proxy;
    controlled.proxy = &proxy;
    if (!create(controller, GORC_PEER_ROLE_CONTROLLER) || !create(controlled, GORC_PEER_ROLE_CONTROLLED)) return false;
    char *offer = nullptr;
    char *answer = nullptr;
    bool ok = gorc_peer_create_offer(controller.peer, &offer) == GORC_OK &&
              gorc_peer_create_answer(controlled.peer, withoutCandidates(offer).c_str(), &answer) == GORC_OK &&
              gorc_peer_set_remote_answer(controller.peer, withoutCandidates(answer).c_str()) == GORC_OK;
    if (ok && std::string(answer).find("transport-cc") == std::string::npos) {
        std::fprintf(stderr, "answer 里没有协商传输层反馈\n");
        ok = false;
    }
    gorc_free(offer);
    gorc_free(answer);
    ok = ok && waitConnected(controller) && waitConnected(controlled);
    gorc_video_sender_config config{};
    config.source = GORC_VIDEO_SOURCE_TEST_NOISE;
    config.max_long_side = 1280;
    config.fps = 60;
    config.bitrate_kbps = 12000;
    ok = ok && gorc_video_receiver_start(controller.peer, nullptr) == GORC_OK && gorc_video_sender_start(controlled.peer, &config) == GORC_OK;
    if (ok) {
        proxy.enable();
        const auto begin = Clock::now();
        std::vector<int> samples(phases.size(), 0);
        std::vector<uint64_t> first(phases.size(), 0);
        for (double t = 0; t < seconds; t = std::chrono::duration<double>(Clock::now() - begin).count()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(200));
            gorc_network_state network{};
            if (gorc_peer_get_network(controlled.peer, &network) == GORC_OK) {
                const bool narrow = network.available_kbps < 8000;
                gorc_video_sender_set_target(controlled.peer, narrow ? 640 : 1280, narrow ? 30 : 60,
                                             std::min(capKbps, network.available_kbps * 9 / 10));
            }
            gorc_video_latency latency{};
            gorc_video_get_latency(controller.peer, &latency);
            gorc_video_stats received{};
            gorc_video_get_stats(controller.peer, &received);
            for (size_t i = 0; i < phases.size(); ++i) {
                if (t < phases[i].from || t >= phases[i].to) continue;
                if (samples[i]++ == 0) first[i] = received.frames_decoded;
                phases[i].decoded = received.frames_decoded - first[i];
                phases[i].availableKbps += network.available_kbps;
                phases[i].p95Ms += latency.p95_us / 1000.0;
                phases[i].worstP95Ms = std::max(phases[i].worstP95Ms, latency.p95_us / 1000.0);
            }
            if (std::getenv("GORC_TEST_VERBOSE") != nullptr) {
                gorc_video_stats sent{};
                gorc_video_get_stats(controlled.peer, &sent);
                std::printf("  %.1f s：可用 %d kbps，往返 %d ms，丢包 %d‰，延迟 P95 %.0f ms；发 %llu（关键帧 %llu）解 %llu；代理转发 %d 丢 %d\n", t,
                            network.available_kbps, network.rtt_ms, network.loss_permille, latency.p95_us / 1000.0,
                            static_cast<unsigned long long>(sent.frames_sent), static_cast<unsigned long long>(sent.keyframes_sent),
                            static_cast<unsigned long long>(received.frames_decoded), proxy.forwarded(), proxy.dropped());
            }
        }
        for (size_t i = 0; i < phases.size(); ++i) {
            phases[i].availableKbps /= std::max(1, samples[i]);
            phases[i].p95Ms /= std::max(1, samples[i]);
        }
        gorc_video_stats sent{};
        gorc_video_get_stats(controlled.peer, &sent);
        keyframes = sent.keyframes_sent;
        if (dropped != nullptr) *dropped = proxy.dropped();
    }
    gorc_peer_destroy(controller.peer);
    gorc_peer_destroy(controlled.peer);
    return ok;
}

/** 带宽骤降再恢复（docs/04 §12.2）：40 → 5 → 40 Mbps。 */
bool checkBandwidth() {
    Impairment impairment;
    impairment.kbps = [](double t) { return t < 5 || t >= 13 ? 40000 : 5000; };
    // 延迟统计是最近 2 秒的分位数，稳定阶段从骤降后近 5 秒算起，不把过渡期算进去。
    std::vector<Phase> phases{{2, 5}, {6.2, 7.2}, {9.8, 13}, {22, 26}};
    uint64_t keyframes = 0;
    if (!runBandwidth(impairment, 26, 20000, phases, keyframes)) {
        std::fprintf(stderr, "带宽骤降：没有跑起来\n");
        return false;
    }
    const char *names[] = {"40 Mbps", "骤降后第 2 秒", "5 Mbps 稳定", "恢复 40 Mbps"};
    for (size_t i = 0; i < phases.size(); ++i) {
        std::printf("%s：估计 %.1f Mbps，延迟 P95 平均 %.0f ms、最差 %.0f ms，解码 %.0f fps\n", names[i], phases[i].availableKbps / 1000,
                    phases[i].p95Ms, phases[i].worstP95Ms, static_cast<double>(phases[i].decoded) / (phases[i].to - phases[i].from));
    }
    std::printf("关键帧共 %llu 个\n", static_cast<unsigned long long>(keyframes));
    bool passed = true;
    const auto require = [&](bool condition, const char *message) {
        if (condition) return;
        std::fprintf(stderr, "带宽骤降：%s\n", message);
        passed = false;
    };
    require(phases[0].availableKbps > 15000, "带宽充足时应能用上");
    require(phases[1].availableKbps < 7000, "骤降后应在 1 秒多内降到瓶颈附近");
    require(phases[2].availableKbps > 2000 && phases[2].availableKbps < 6000, "应稳定在瓶颈附近");
    require(phases[2].p95Ms < 250, "降速之后不应留下累积延迟");
    require(enoughFrames(phases[2].decoded, 30), "降速之后画面应继续更新");
    require(phases[3].availableKbps > 12000, "带宽恢复后应能升回来");
    return passed;
}

/**
 * 信道繁忙的 Wi-Fi：带宽断崖几秒把估计压到底，之后带宽充足，但包一阵一阵地到。真机上遇到过估计困在几百 kbps 几分钟回不来（2026-12-23）。
 */
bool checkBusyWifi() {
    Impairment impairment;
    impairment.kbps = [](double t) { return t < 3 ? 800 : 150000; };
    impairment.delayMs = 3;
    impairment.stallMs = 100;
    std::vector<Phase> phases{{2, 3}, {13, 23}};
    uint64_t keyframes = 0;
    if (!runBandwidth(impairment, 23, 20000, phases, keyframes)) {
        std::fprintf(stderr, "繁忙的 Wi-Fi：没有跑起来\n");
        return false;
    }
    std::printf("繁忙的 Wi-Fi：断崖时估计 %.1f Mbps，恢复 10 秒后 %.1f Mbps，延迟 P95 平均 %.0f ms，解码 %.0f fps，关键帧 %llu 个\n",
                phases[0].availableKbps / 1000, phases[1].availableKbps / 1000, phases[1].p95Ms,
                static_cast<double>(phases[1].decoded) / (phases[1].to - phases[1].from), static_cast<unsigned long long>(keyframes));
    // 停顿占了六成时间，恢复快慢看运气：几十轮里偶尔有一轮的探测次次撞上停顿，只能每秒 8% 地爬，这时约 1.3 Mbps、13 fps、关键帧仍只有几个。
    // 要防的是困在低速、反复丢帧要关键帧（修复前每秒只剩 2 帧、关键帧 35 个以上），门槛定在两者之间。
    if (phases[1].availableKbps > 1000 && enoughFrames(phases[1].decoded, 70) && keyframes <= 25) return true;
    std::fprintf(stderr, "繁忙的 Wi-Fi：带宽恢复后没有升回来，或画面卡住\n");
    return false;
}

/**
 * 受干扰的 Wi-Fi：每次停几百毫秒，还丢包，带宽本身够用。真机上遇到过估计掉到 300 kbps 后，因为延迟一直偏高而不再探测，
 * 几分钟都是最低画质（2026-12-23）。
 */
bool checkInterferedWifi() {
    Impairment impairment;
    impairment.kbps = [](double t) { return t < 3 ? 800 : 100000; };
    impairment.delayMs = 3;
    impairment.stallMs = 600;
    impairment.queueMs = 2500;  // 同一个 Wi-Fi 上实测往返到 1.9 秒也没有丢
    impairment.loss = 0.02;
    std::vector<Phase> phases{{2, 3}, {13, 23}};
    uint64_t keyframes = 0;
    if (!runBandwidth(impairment, 23, 20000, phases, keyframes)) {
        std::fprintf(stderr, "受干扰的 Wi-Fi：没有跑起来\n");
        return false;
    }
    std::printf("受干扰的 Wi-Fi：断崖时估计 %.1f Mbps，恢复 10 秒后 %.1f Mbps，解码 %.0f fps，关键帧 %llu 个\n", phases[0].availableKbps / 1000,
                phases[1].availableKbps / 1000, static_cast<double>(phases[1].decoded) / (phases[1].to - phases[1].from),
                static_cast<unsigned long long>(keyframes));
    // 经过代理时链路按 P2P 的保守规则估计，恢复快慢看运气：修复后 0.6–30 Mbps、每秒 4–34 帧，两项很少同时偏低；
    // 修复前总是都低（0.3–0.4 Mbps、3–7 帧）。
    if (phases[1].availableKbps > 800 || enoughFrames(phases[1].decoded, 75)) return true;
    std::fprintf(stderr, "受干扰的 Wi-Fi：困在低速，画面几乎不动\n");
    return false;
}

/**
 * Wi-Fi 每隔几秒整个停住几百毫秒：反馈也停了，发送端若照发不误，会灌满手机的系统发送缓冲区（约 1.1 MB），之后的包在本机就被丢掉，
 * 要靠重传补，缓冲区里又全是旧画面。真机上一小时丢过 1.6 万个包（2026-12-23）。
 */
bool checkPausingWifi() {
    Impairment impairment;
    impairment.kbps = [](double) { return 150000; };
    impairment.delayMs = 5;
    impairment.queueMs = 5000;
    impairment.queueBytes = 1100000;
    impairment.pauseEveryMs = 3000;
    impairment.pauseMs = 600;
    std::vector<Phase> phases{{2, 14}};
    uint64_t keyframes = 0;
    int dropped = 0;
    if (!runBandwidth(impairment, 14, 50000, phases, keyframes, &dropped)) {
        std::fprintf(stderr, "Wi-Fi 停顿：没有跑起来\n");
        return false;
    }
    std::printf("Wi-Fi 停顿：估计 %.1f Mbps，延迟 P95 平均 %.0f ms，解码 %.0f fps，关键帧 %llu 个，缓冲区满丢掉 %d 个包\n",
                phases[0].availableKbps / 1000, phases[0].p95Ms, static_cast<double>(phases[0].decoded) / (phases[0].to - phases[0].from),
                static_cast<unsigned long long>(keyframes), dropped);
    if (dropped <= 50 && phases[0].availableKbps > 10000 && enoughFrames(phases[0].decoded, 240)) return true;
    std::fprintf(stderr, "Wi-Fi 停顿：停顿期间仍在往里灌，或停顿之后没有恢复\n");
    return false;
}

/**
 * Wi-Fi 一边零星丢包、一边停顿：请求了重传之后链路停住几百毫秒，重传的包就排在恢复后的头一批里。停住的时间不能算进等待的截止时间，
 * 否则恢复后的第一个包就会触发“超时”，白白多要一个关键帧。真机上 67 分钟里放弃过 662 次（2026-12-23）。
 */
bool checkLossyWifi() {
    Impairment impairment;
    impairment.kbps = [](double) { return 150000; };
    impairment.delayMs = 5;
    impairment.queueMs = 5000;
    impairment.loss = 0.01;
    impairment.stallMs = 400;
    impairment.stallGapMs = 1000;
    std::vector<Phase> phases{{2, 14}};
    uint64_t keyframes = 0;
    if (!runBandwidth(impairment, 14, 30000, phases, keyframes)) {
        std::fprintf(stderr, "丢包加停顿：没有跑起来\n");
        return false;
    }
    std::printf("丢包加停顿：估计 %.1f Mbps，延迟 P95 平均 %.0f ms，解码 %.0f fps，关键帧 %llu 个\n", phases[0].availableKbps / 1000, phases[0].p95Ms,
                static_cast<double>(phases[0].decoded) / (phases[0].to - phases[0].from), static_cast<unsigned long long>(keyframes));
    // 起步时重建编码器就有 3 个关键帧。修复前共 5–8 个、修复后 4–5 个，差别受停顿时机影响，精确的规则由 frame_assembler_test 锁定，
    // 这里只防明显变差。
    if (enoughFrames(phases[0].decoded, 360) && keyframes <= 10) return true;
    std::fprintf(stderr, "丢包加停顿：画面卡住，或反复请求关键帧\n");
    return false;
}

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

void onLog(int, const char *tag, const char *message, void *) { std::printf("[%s] %s\n", tag, message); }

}  // namespace

int main() {
    // GORC_TEST_VERBOSE=1 打印引擎日志，GORC_TEST_ONLY=bandwidth / wifi / interfered / pause / lossy 只跑带宽骤降 / 繁忙 Wi-Fi /
    // 受干扰的 Wi-Fi / Wi-Fi 停顿 / 丢包加停顿，排查用。
    if (std::getenv("GORC_TEST_VERBOSE") != nullptr) gorc_set_log_callback(onLog, nullptr, GORC_LOG_INFO);
    Impairment clean;
    const Outcome baseline = runScenario(clean, 2);
    if (!baseline.supported) {
        std::printf("loss_test：本平台不支持视频，已跳过\n");
        return 77;
    }
    machineSpeed = std::min(1.0, static_cast<double>(baseline.decoded) / 2 / 55);
    std::printf("基准：每秒解码 %.0f 帧，帧数门槛按 %.2f 折算\n", static_cast<double>(baseline.decoded) / 2, machineSpeed);
    const char *only = std::getenv("GORC_TEST_ONLY");
    if (only != nullptr && std::string(only) == "bandwidth") return checkBandwidth() ? 0 : 1;
    if (only != nullptr && std::string(only) == "wifi") return checkBusyWifi() ? 0 : 1;
    if (only != nullptr && std::string(only) == "interfered") return checkInterferedWifi() ? 0 : 1;
    if (only != nullptr && std::string(only) == "pause") return checkPausingWifi() ? 0 : 1;
    if (only != nullptr && std::string(only) == "lossy") return checkLossyWifi() ? 0 : 1;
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
    passed = checkBandwidth() && passed;
    passed = checkBusyWifi() && passed;
    passed = (checkInterferedWifi() || checkInterferedWifi()) && passed;  // 偶尔运气不好，允许重来一次；修复前两次都过不了
    passed = checkPausingWifi() && passed;
    passed = checkLossyWifi() && passed;
    return passed ? 0 : 1;
}
