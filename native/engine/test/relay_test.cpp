// “强制中继”（GORC_ICE_POLICY_RELAY，docs/02 §5.2）：在本机起一个真实的 TURN 服务器（libjuice 自带），验证
// 1. 只有一端强制中继时照样连得上，两端看到的链路都是中继，数据能双向收发；
// 2. 强制中继的一端只公布中继候选；
// 3. 对方给的主机候选（单独发来的，或夹在 SDP 里的）一个包都收不到——收到就等于看到了我们的地址；不强制时收得到（对照）；
// 4. 对方谎称是“中继”的地址也不行：不在我们自己的中继服务器上就不发。
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <juice/juice.h>
#include <net/if.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "transport/relay_only.hpp"

namespace {

int failures = 0;

/**
 * 两端用的本机地址：网卡上的，与中继的 127.0.0.1 不同。中继按 IP 放行，地址相同的话，对方直接发来的包会被当成从它的中继
 * 发来的——实际使用时两端与中继不在同一个 IP 上。没有网卡（个别容器）时只能都用回环地址。
 */
std::string hostAddress() {
    std::string found = "127.0.0.1";
    ifaddrs *interfaces = nullptr;
    if (getifaddrs(&interfaces) != 0) return found;
    for (const ifaddrs *item = interfaces; item != nullptr; item = item->ifa_next) {
        if (item->ifa_addr == nullptr || item->ifa_addr->sa_family != AF_INET) continue;
        if ((item->ifa_flags & IFF_UP) == 0 || (item->ifa_flags & (IFF_LOOPBACK | IFF_POINTOPOINT)) != 0) continue;
        char text[INET_ADDRSTRLEN] = {};
        inet_ntop(AF_INET, &reinterpret_cast<const sockaddr_in *>(item->ifa_addr)->sin_addr, text, sizeof(text));
        found = text;
        break;
    }
    freeifaddrs(interfaces);
    return found;
}

const std::string kHost = hostAddress();

void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "  通过" : "  失败", what);
    if (!ok) ++failures;
}

struct Side {
    gorc_peer *peer = nullptr;
    Side *other = nullptr;
    std::mutex mutex;
    std::condition_variable changed;
    std::vector<std::string> candidates;
    int state = -1;
    int path = -1;
    bool open = false;
    int received = 0;

    bool waitFor(int timeoutMs, const std::function<bool()> &predicate) {
        std::unique_lock<std::mutex> lock(mutex);
        return changed.wait_for(lock, std::chrono::milliseconds(timeoutMs), predicate);
    }
};

template <typename Body>
void update(void *user, Body body) {
    auto *side = static_cast<Side *>(user);
    {
        std::lock_guard<std::mutex> lock(side->mutex);
        body(*side);
    }
    side->changed.notify_all();
}

void onCandidate(void *user, const char *candidate, const char *mid) {
    auto *side = static_cast<Side *>(user);
    update(user, [&](Side &self) { self.candidates.emplace_back(candidate); });
    if (side->other != nullptr) gorc_peer_add_remote_candidate(side->other->peer, candidate, mid);
}
void onState(void *user, int state) {
    update(user, [&](Side &self) { self.state = state; });
}
void onPath(void *user, int path) {
    update(user, [&](Side &self) { self.path = path; });
}
void onOpen(void *user, int) {
    update(user, [](Side &self) { self.open = true; });
}
void onClosed(void *, int) {}
void onMessage(void *user, int, const uint8_t *, size_t, int) {
    update(user, [](Side &self) { ++self.received; });
}

class Turn {
public:
    Turn() {
        juice_set_log_level(JUICE_LOG_LEVEL_NONE);
        juice_server_credentials_t credentials{"user", "secret", 0};
        juice_server_config_t config{};
        config.credentials = &credentials;
        config.credentials_count = 1;
        config.max_allocations = 32;
        config.max_peers = 32;
        config.bind_address = "127.0.0.1";
        config.realm = "gorc-test";
        server_ = juice_server_create(&config);
        if (server_ != nullptr) url_ = "turn:127.0.0.1:" + std::to_string(juice_server_get_port(server_)) + "?transport=udp";
    }
    ~Turn() {
        if (server_ != nullptr) juice_server_destroy(server_);
    }
    bool running() const { return server_ != nullptr; }
    const std::string &url() const { return url_; }

private:
    juice_server_t *server_ = nullptr;
    std::string url_;
};

bool create(Side &side, const Turn &turn, int role, int policy) {
    static const gorc_channel_spec channel{0, "gorc-control", 1, -1};
    const gorc_ice_server server{turn.url().c_str(), "user", "secret"};
    gorc_peer_config config{};
    config.role = role;
    config.ice_servers = &server;
    config.ice_server_count = 1;
    config.ice_transport_policy = policy;
    config.channels = &channel;
    config.channel_count = 1;
    config.bind_address = kHost.c_str();
    const gorc_peer_callbacks callbacks{onCandidate, onState, onPath, onOpen, onClosed, onMessage};
    return gorc_peer_create(&config, &callbacks, &side, &side.peer) == GORC_OK;
}

bool hasDirectCandidate(const std::string &sdp) {
    return sdp.find("typ host") != std::string::npos || sdp.find("typ srflx") != std::string::npos || sdp.find(kHost) != std::string::npos;
}

void testConnects(const Turn &turn, int controllerPolicy, int controlledPolicy, const char *name) {
    std::printf("%s\n", name);
    Side controller;
    Side controlled;
    controller.other = &controlled;
    controlled.other = &controller;
    if (!create(controller, turn, GORC_PEER_ROLE_CONTROLLER, controllerPolicy) ||
        !create(controlled, turn, GORC_PEER_ROLE_CONTROLLED, controlledPolicy)) {
        check(false, "创建连接");
        return;
    }
    char *offer = nullptr;
    char *answer = nullptr;
    check(gorc_peer_create_offer(controller.peer, &offer) == GORC_OK &&
              gorc_peer_create_answer(controlled.peer, offer, &answer) == GORC_OK &&
              gorc_peer_set_remote_answer(controller.peer, answer) == GORC_OK,
          "交换 SDP");
    // SDP 里也可能带着候选，强制中继的一端不能在那里露出地址。
    const std::string offerSdp = offer != nullptr ? offer : "";
    const std::string answerSdp = answer != nullptr ? answer : "";
    if (controllerPolicy == GORC_ICE_POLICY_RELAY) check(!hasDirectCandidate(offerSdp), "offer 里没有本机地址");
    if (controlledPolicy == GORC_ICE_POLICY_RELAY) check(!hasDirectCandidate(answerSdp), "answer 里没有本机地址");
    gorc_free(offer);
    gorc_free(answer);
    const bool open = controller.waitFor(15000, [&] { return controller.open; }) &&
                      controlled.waitFor(5000, [&] { return controlled.open; });
    check(open, "数据通道打开");
    if (open) {
        const uint8_t hello[] = {1, 2, 3};
        gorc_channel_send(controller.peer, 0, hello, sizeof(hello), 1);
        gorc_channel_send(controlled.peer, 0, hello, sizeof(hello), 1);
        check(controller.waitFor(5000, [&] { return controller.received > 0; }) &&
                  controlled.waitFor(5000, [&] { return controlled.received > 0; }),
              "双向收发");
        if (kHost != "127.0.0.1") {
            check(controller.waitFor(3000, [&] { return controller.path == GORC_PATH_RELAY; }) &&
                      controlled.waitFor(3000, [&] { return controlled.path == GORC_PATH_RELAY; }),
                  "两端都走中继");
        }
    }
    for (Side *side : {&controller, &controlled}) {
        if ((side == &controller ? controllerPolicy : controlledPolicy) != GORC_ICE_POLICY_RELAY) continue;
        std::lock_guard<std::mutex> lock(side->mutex);
        bool clean = !side->candidates.empty();
        for (const auto &candidate : side->candidates) {
            clean = clean && candidate.find("typ relay") != std::string::npos && candidate.find("raddr 0.0.0.0") != std::string::npos;
        }
        check(clean, "只公布中继候选，且不带本机地址");
    }
    controller.other = nullptr;
    controlled.other = nullptr;
    gorc_peer_destroy(controller.peer);
    gorc_peer_destroy(controlled.peer);
}

std::string withoutCandidates(std::string sdp) {
    for (size_t line = sdp.find("a=candidate:"); line != std::string::npos; line = sdp.find("a=candidate:", line)) {
        sdp.erase(line, sdp.find('\n', line) - line + 1);
    }
    return sdp;
}

/** 冒充对方的一个 UDP 端口：收到任何包就说明对方看到了我们的地址。 */
class Listener {
public:
    Listener() : socket_(socket(AF_INET, SOCK_DGRAM, 0)) {
        sockaddr_in address{};
        address.sin_family = AF_INET;
        inet_pton(AF_INET, kHost.c_str(), &address.sin_addr);  // 和两端用同一个地址，与真实的主机候选一样
        socklen_t length = sizeof(address);
        if (bind(socket_, reinterpret_cast<sockaddr *>(&address), sizeof(address)) == 0 &&
            getsockname(socket_, reinterpret_cast<sockaddr *>(&address), &length) == 0) {
            port_ = ntohs(address.sin_port);
        }
    }
    ~Listener() { close(socket_); }
    std::string candidate(const char *type) const {
        return "candidate:1 1 UDP 2122317823 " + kHost + " " + std::to_string(port_) + " typ " + type +
               (std::string(type) == "host" ? "" : " raddr 0.0.0.0 rport 0");
    }
    bool receives(int timeoutMs) const {
        timeval timeout{timeoutMs / 1000, (timeoutMs % 1000) * 1000};
        setsockopt(socket_, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
        char buffer[1500];
        return recv(socket_, buffer, sizeof(buffer), 0) > 0;
    }

private:
    int socket_;
    int port_ = 0;
};

std::mutex logMutex;
std::vector<std::string> logs;

/** 引擎日志先攒着，只在结果不对时打印，查原因用。 */
void onLog(int, const char *tag, const char *message, void *) {
    std::lock_guard<std::mutex> lock(logMutex);
    logs.push_back(std::string("[") + tag + "] " + message);
}

/** 向 [policy] 的主控端给出两个主机候选（一个夹在 answer 里，一个单独发），看有没有包发过去。 */
bool sendsToHost(const Turn &turn, int policy) {
    Side controller;
    Side controlled;
    Listener embedded;
    Listener trickled;
    if (!create(controller, turn, GORC_PEER_ROLE_CONTROLLER, policy) ||
        !create(controlled, turn, GORC_PEER_ROLE_CONTROLLED, GORC_ICE_POLICY_ALL)) {
        check(false, "创建连接");
        return true;
    }
    char *offer = nullptr;
    char *answer = nullptr;
    gorc_peer_create_offer(controller.peer, &offer);
    // 只借它生成 answer，不能让两端真的连上，否则就不会再去试下面这两个候选。候选收集得快时 offer、answer 里都带着真实地址，
    // 两边都要去掉：只去掉 answer 里的，它拿着 offer 里的地址，可能赶在关掉之前就连过来。
    gorc_peer_create_answer(controlled.peer, withoutCandidates(offer != nullptr ? offer : "").c_str(), &answer);
    gorc_peer_destroy(controlled.peer);
    std::string sdp = withoutCandidates(answer != nullptr ? answer : "");
    // 第一个 m= 段里加一行候选。
    const size_t line = sdp.find("a=mid:");
    if (line != std::string::npos) sdp.insert(line, "a=" + embedded.candidate("host") + "\r\n");
    const std::string mid = line == std::string::npos ? "0" : sdp.substr(sdp.find("a=mid:") + 6, sdp.find("\r\n", sdp.find("a=mid:")) - sdp.find("a=mid:") - 6);
    check(gorc_peer_set_remote_answer(controller.peer, sdp.c_str()) == GORC_OK, "设置 answer");
    gorc_peer_add_remote_candidate(controller.peer, trickled.candidate("host").c_str(), mid.c_str());
    const bool one = embedded.receives(2500);
    const bool two = trickled.receives(1000);
    gorc_free(offer);
    gorc_free(answer);
    gorc_peer_destroy(controller.peer);
    return one || two;
}

void testRules() {
    using gorc::transport::RelayOnly;
    std::printf("候选的取舍\n");
    RelayOnly gate;
    check(gate.check(false, "203.0.113.5") == RelayOnly::Verdict::DROP, "主机与反射候选不用");
    check(gate.check(true, "198.51.100.7") == RelayOnly::Verdict::WAIT, "自己的中继地址还不知道时先等");
    gate.addOwn("198.51.100.7");
    check(gate.check(true, "198.51.100.7") == RelayOnly::Verdict::ACCEPT, "同一台中继服务器上的可以用");
    check(gate.check(true, "203.0.113.5") == RelayOnly::Verdict::DROP, "冒充中继的别的地址不用");
    check(gate.check(true, std::nullopt) == RelayOnly::Verdict::DROP, "要解析域名的不用");
}

}  // namespace

int main() {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    Turn turn;
    if (!turn.running()) {
        std::printf("起不来本机中继服务器\n");
        return 1;
    }
    if (kHost == "127.0.0.1") std::printf("没有可用的网卡地址，两端与中继同用回环地址\n");
    testRules();
    testConnects(turn, GORC_ICE_POLICY_RELAY, GORC_ICE_POLICY_ALL, "只有主控端强制中继");
    testConnects(turn, GORC_ICE_POLICY_ALL, GORC_ICE_POLICY_RELAY, "只有被控端强制中继");
    testConnects(turn, GORC_ICE_POLICY_RELAY, GORC_ICE_POLICY_RELAY, "两端都强制中继");
    std::printf("向对方的主机候选发包\n");
    gorc_set_log_callback(onLog, nullptr, GORC_LOG_DEBUG);
    const bool sends = sendsToHost(turn, GORC_ICE_POLICY_ALL);
    gorc_set_log_callback(nullptr, nullptr, GORC_LOG_DEBUG);
    check(sends, "不强制时会发（对照）");
    if (!sends) {
        std::lock_guard<std::mutex> lock(logMutex);
        for (const auto &line : logs) std::printf("    %s\n", line.c_str());
    }
    check(!sendsToHost(turn, GORC_ICE_POLICY_RELAY), "强制中继时一个包都不发");
    std::printf(failures == 0 ? "全部通过\n" : "%d 项失败\n", failures);
    return failures == 0 ? 0 : 1;
}
