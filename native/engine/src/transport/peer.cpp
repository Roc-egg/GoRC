// 对端连接的实现，见 peer.hpp 与 engine.h。
//
// 关键约定：
// - 关闭 libdatachannel 的自动协商（disableAutoNegotiation）：offer/answer 只在调用方要求时生成，
//   新建通道或轨道不会自行触发重新协商，SDP 的交换时机完全由会话层（经加密通道）掌握。
// - 数据通道全部预协商（negotiated + 固定 id），两端在创建连接时就建好，SDP 里只有一条 application 媒体行。
// - 视频：主控端 offer 中放 recvonly 的 H.264；被控端从 offer 的轨道里挑一个 packetization-mode=1 的 H.264
//   负载类型，答复 sendonly，并挂上 RTP 打包、发送报告、NACK 重传与 PLI 处理。
// - 延迟统计（docs/04 §11）：offer 带 abs-capture-time 扩展，被控端每帧写入引擎时钟的采集时刻；主控端在接收链上
//   读出扩展、按 RTP 时间戳对上组好的帧，解码交给显示时记下“呈现 − 采集”（时钟偏差由会话层的 clock-ping 求出）。
// - 日志不记 SDP 全文、候选与指纹（docs/05 §6），只记角色、状态、链路类型与计数。
#include "transport/peer.hpp"

#include <algorithm>
#include <cctype>
#include <chrono>
#include <random>
#include <set>
#include <sstream>
#include <utility>

#include "audio/audio_receiver.hpp"
#include "audio/audio_sender.hpp"
#include "rtp/audio_receive_handler.hpp"
#include "rtp/twcc.hpp"
#include "rtp/video_receive_handler.hpp"
#include "rtp/video_send_handler.hpp"
#include "transport/rtc_logging.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::transport {
namespace {

constexpr const char *kTag = "peer";
constexpr const char *kVideoMid = "video";
constexpr const char *kAudioMid = "audio";
constexpr size_t kMaxChannels = 16;
constexpr int kMaxChannelId = 1023;

// docs/04 §9：offer 按偏好排列，High 在前，Constrained Baseline 兜底；level 5.2 覆盖 4K。
// level-asymmetry-allowed=1 让发送端可以用高于协商值的 level，硬件编码器自选 level 时不必对齐。
constexpr int kH264HighPayloadType = 96;
constexpr int kH264BaselinePayloadType = 97;
constexpr const char *kH264HighFmtp = "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640034";
constexpr const char *kH264BaselineFmtp = "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e034";

// abs-capture-time（docs/04 §9）：一字节头的扩展 id 只能是 1–14。
constexpr int kAbsCaptureTimeId = 4;
constexpr const char *kAbsCaptureTimeUri = "http://www.webrtc.org/experiments/rtp-hdrext/abs-capture-time";

// 传输层反馈（docs/04 §4）：每个包带传输序号，接收端逐包回报到达时刻，发送端据此估计带宽。
constexpr int kTwccId = 5;
constexpr const char *kTwccFeedback = "transport-cc";

// 声音（docs/04 §10）。立体声要双方都写明，否则按单声道解。
constexpr int kOpusPayloadType = 111;
constexpr const char *kOpusFmtp = "minptime=10;stereo=1;sprop-stereo=1";

/**
 * 带宽估计的起点与上限（docs/04 §4 第 7 条）：起点取各类链路通常能稳定承受的值，与 core:media 的 AssumedNetwork 一致；
 * 上限为画质档位码率上限除以 0.9 的余量，再高也用不上。
 */
struct LinkBandwidth {
    int startKbps;
    int maxKbps;
};
constexpr LinkBandwidth kLanBandwidth{30000, 90000};
constexpr LinkBandwidth kP2pBandwidth{6000, 45000};
constexpr LinkBandwidth kRelayBandwidth{4000, 45000};
/** 编码码率占估计带宽的比例，与 QualityPolicy.BANDWIDTH_HEADROOM 相同。 */
constexpr double kBandwidthHeadroom = 0.9;

thread_local const Peer *dispatchingPeer = nullptr;

const char *roleName(int role) { return role == GORC_PEER_ROLE_CONTROLLER ? "主控端" : "被控端"; }

int toPeerState(rtc::PeerConnection::State state) {
    switch (state) {
        case rtc::PeerConnection::State::New:
            return GORC_PEER_STATE_NEW;
        case rtc::PeerConnection::State::Connecting:
            return GORC_PEER_STATE_CONNECTING;
        case rtc::PeerConnection::State::Connected:
            return GORC_PEER_STATE_CONNECTED;
        case rtc::PeerConnection::State::Disconnected:
            return GORC_PEER_STATE_DISCONNECTED;
        case rtc::PeerConnection::State::Failed:
            return GORC_PEER_STATE_FAILED;
        case rtc::PeerConnection::State::Closed:
            return GORC_PEER_STATE_CLOSED;
    }
    return GORC_PEER_STATE_FAILED;
}

const char *stateName(int state) {
    static const char *const names[] = {"new", "connecting", "connected", "disconnected", "failed", "closed"};
    return state >= 0 && state <= GORC_PEER_STATE_CLOSED ? names[state] : "unknown";
}

const char *candidateTypeName(rtc::Candidate::Type type) {
    switch (type) {
        case rtc::Candidate::Type::Host:
            return "host";
        case rtc::Candidate::Type::ServerReflexive:
            return "srflx";
        case rtc::Candidate::Type::PeerReflexive:
            return "prflx";
        case rtc::Candidate::Type::Relayed:
            return "relay";
        default:
            return "unknown";
    }
}

// docs/02 §5.1：任一方为 relay → 中继；双方都是 host → 局域网直连；其余为打洞成功的 P2P。
int pathOf(rtc::Candidate::Type local, rtc::Candidate::Type remote) {
    using Type = rtc::Candidate::Type;
    if (local == Type::Relayed || remote == Type::Relayed) return GORC_PATH_RELAY;
    if (local == Type::Host && remote == Type::Host) return GORC_PATH_LAN_DIRECT;
    return GORC_PATH_P2P;
}

bool equalsIgnoreCase(const std::string &a, const std::string &b) {
    return a.size() == b.size() && std::equal(a.begin(), a.end(), b.begin(), [](char x, char y) {
               return std::tolower(static_cast<unsigned char>(x)) == std::tolower(static_cast<unsigned char>(y));
           });
}

// 私有、链路本地、回环地址（IPv4 的 10/8、172.16/12、192.168/16、169.254/16、127/8；IPv6 的 fc00::/7、fe80::/10、::1）。
bool isPrivateAddress(const std::string &address) {
    if (address.find(':') == std::string::npos) {
        // 只取前两段：判断私有网段用不到后两段。
        unsigned octets[2] = {0, 0};
        size_t index = 0;
        size_t digits = 0;
        for (char ch : address) {
            if (ch == '.') {
                if (digits == 0) return false;
                if (++index == 2) break;
                digits = 0;
            } else if (ch >= '0' && ch <= '9' && digits < 3) {
                octets[index] = octets[index] * 10 + static_cast<unsigned>(ch - '0');
                ++digits;
            } else {
                return false;
            }
        }
        if (index < 2) return false;
        const unsigned a = octets[0];
        const unsigned b = octets[1];
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168) || (a == 169 && b == 254) || a == 127;
    }
    std::string lower(address);
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char ch) { return static_cast<char>(std::tolower(ch)); });
    return lower == "::1" || lower.rfind("fc", 0) == 0 || lower.rfind("fd", 0) == 0 || lower.rfind("fe8", 0) == 0 ||
           lower.rfind("fe9", 0) == 0 || lower.rfind("fea", 0) == 0 || lower.rfind("feb", 0) == 0;
}

// 主机候选的端口。浏览器用 mDNS 主机名（xxx.local）隐藏真实地址，libdatachannel 存下的是未解析的候选，取不到地址与端口，
// 只能从候选行里读。
std::optional<uint16_t> hostCandidatePort(const rtc::Candidate &candidate) {
    if (candidate.type() != rtc::Candidate::Type::Host) return std::nullopt;
    if (candidate.isResolved()) return candidate.port();
    std::istringstream line(candidate.candidate());
    std::string foundation, component, transport, priority, node, service;
    line >> foundation >> component >> transport >> priority >> node >> service;
    const bool numeric = std::all_of(service.begin(), service.end(), [](unsigned char ch) { return std::isdigit(ch) != 0; });
    if (service.empty() || service.size() > 5 || !numeric) return std::nullopt;
    const unsigned long value = std::stoul(service);
    if (value == 0 || value > 65535) return std::nullopt;
    return static_cast<uint16_t>(value);
}

// 选中候选对里的 prflx（对端反射）还原成真实类型（docs/02 §5.1），[candidates] 是同一方已知的候选：
// - Trickle ICE 下对方的连通性检查常常先于它的候选到达：按地址与端口对上的候选为准；
// - 浏览器只公布默认路由网卡上的主机候选（没有摄像头、麦克风授权时），或用 mDNS 主机名隐藏地址，实际却从局域网的
//   另一个地址、用同一个套接字发出：来自私有地址、端口与这一方某个主机候选相同的 prflx 按主机候选算。
rtc::Candidate::Type resolveCandidateType(const rtc::Candidate &selected, const std::vector<rtc::Candidate> &candidates) {
    using Type = rtc::Candidate::Type;
    if (selected.type() != Type::PeerReflexive) return selected.type();
    const auto address = selected.address();
    const auto port = selected.port();
    if (!port) return selected.type();
    for (const auto &candidate : candidates) {
        if (candidate.type() != Type::PeerReflexive && candidate.isResolved() && candidate.address() == address &&
            candidate.port() == port) {
            return candidate.type();
        }
    }
    if (address && isPrivateAddress(*address)) {
        for (const auto &candidate : candidates) {
            if (hostCandidatePort(candidate) == port) return Type::Host;
        }
    }
    return selected.type();
}

// 对端 SDP 是不可信输入：解析失败按参数错误返回，异常消息可能带着 SDP 片段，不写进日志。
bool parseDescription(const std::string &sdp, rtc::Description::Type type, std::optional<rtc::Description> &out) {
    try {
        out.emplace(sdp, type);
        return true;
    } catch (const std::exception &) {
        log::warn(kTag, "无法解析对端的 SDP");
        return false;
    }
}

/**
 * 主控端接收链上读 abs-capture-time：在组帧之前看每个 RTP 包，记下（RTP 时间戳 → 采集时刻），onFrame 时按帧的
 * RTP 时间戳取。包内容不改，照常交给后面的组帧。RTP 头与扩展都是对端数据，越界的一律跳过。
 */
class AbsCaptureTimeReader final : public rtc::MediaHandler {
public:
    explicit AbsCaptureTimeReader(int extensionId) : extensionId_(extensionId) {}

    void incoming(rtc::message_vector &messages, const rtc::message_callback &) override {
        for (const auto &message : messages) {
            if (message && message->type == rtc::Message::Binary) inspect(*message);
        }
    }

    /** 取出该 RTP 时间戳的帧的采集时刻（微秒，被控端引擎时钟）；没有时返回 kNoCaptureTime。 */
    int64_t take(uint32_t rtpTimestamp) {
        std::lock_guard<std::mutex> lock(mutex_);
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->first == rtpTimestamp) {
                const int64_t micros = it->second;
                // 只删这一条：重传补上的包排在后续帧之后，不能连带删掉还没交出的帧。放弃的帧靠 kMaxEntries 淘汰。
                entries_.erase(it);
                return micros;
            }
        }
        return video::kNoCaptureTime;
    }

private:
    void inspect(const rtc::Message &message) {
        const size_t size = message.size();
        if (size < sizeof(rtc::RtpHeader)) return;
        const auto *data = reinterpret_cast<const uint8_t *>(message.data());
        // 第二字节 192–223 是 RTCP（rtcp-mux），不是视频包。
        if ((data[0] >> 6) != 2 || (data[1] >= 192 && data[1] <= 223)) return;
        const auto *header = reinterpret_cast<const rtc::RtpHeader *>(data);
        if (!header->extension()) return;
        const size_t csrcBytes = static_cast<size_t>(header->csrcCount()) * 4;
        size_t offset = 12 + csrcBytes;  // 固定头 12 字节 + CSRC
        if (offset + 4 > size) return;
        const uint16_t profile = static_cast<uint16_t>((data[offset] << 8) | data[offset + 1]);
        const size_t length = static_cast<size_t>((data[offset + 2] << 8) | data[offset + 3]) * 4;
        offset += 4;
        if (offset + length > size) return;
        const uint8_t *body = data + offset;
        std::optional<uint64_t> ntp;
        if (profile == 0xBEDE) {
            ntp = findOneByte(body, length);
        } else if ((profile & 0xFFF0) == 0x1000) {
            ntp = findTwoByte(body, length);
        }
        if (!ntp) return;
        const uint32_t timestamp = header->timestamp();
        std::lock_guard<std::mutex> lock(mutex_);
        if (!entries_.empty() && entries_.back().first == timestamp) return;  // 同一帧的后续包
        entries_.emplace_back(timestamp, clock::ntpToMicros(*ntp));
        if (entries_.size() > kMaxEntries) entries_.erase(entries_.begin());
    }

    static uint64_t readNtp(const uint8_t *value) {
        uint64_t ntp = 0;
        for (int i = 0; i < 8; ++i) ntp = (ntp << 8) | value[i];
        return ntp;
    }

    std::optional<uint64_t> findOneByte(const uint8_t *body, size_t length) const {
        size_t i = 0;
        while (i < length) {
            const uint8_t byte = body[i];
            if (byte == 0) {  // 填充
                ++i;
                continue;
            }
            const int id = byte >> 4;
            const size_t len = static_cast<size_t>(byte & 0x0F) + 1;
            if (id == 15 || i + 1 + len > length) return std::nullopt;
            if (id == extensionId_ && len >= 8) return readNtp(body + i + 1);
            i += 1 + len;
        }
        return std::nullopt;
    }

    std::optional<uint64_t> findTwoByte(const uint8_t *body, size_t length) const {
        size_t i = 0;
        while (i + 1 < length) {
            const uint8_t id = body[i];
            if (id == 0) {
                ++i;
                continue;
            }
            const size_t len = body[i + 1];
            if (i + 2 + len > length) return std::nullopt;
            if (id == extensionId_ && len >= 8) return readNtp(body + i + 2);
            i += 2 + len;
        }
        return std::nullopt;
    }

    static constexpr size_t kMaxEntries = 128;
    const int extensionId_;
    std::mutex mutex_;
    std::vector<std::pair<uint32_t, int64_t>> entries_;
};

uint32_t randomSsrc() {
    std::random_device device;
    std::uniform_int_distribution<uint32_t> distribution(1, 0xFFFFFFF0u);
    return distribution(device);
}

}  // namespace

// ---- 回调闸门 ------------------------------------------------------------------------------------

class Peer::GateEntry {
public:
    explicit GateEntry(Peer &peer) : peer_(peer), entered_(peer.enterGate()) {
        if (entered_) {
            previous_ = dispatchingPeer;
            dispatchingPeer = &peer_;
        }
    }
    ~GateEntry() {
        if (!entered_) return;
        dispatchingPeer = previous_;
        peer_.leaveGate();
    }
    GateEntry(const GateEntry &) = delete;
    GateEntry &operator=(const GateEntry &) = delete;
    explicit operator bool() const { return entered_; }

private:
    Peer &peer_;
    const bool entered_;
    const Peer *previous_ = nullptr;
};

bool Peer::enterGate() {
    std::lock_guard<std::mutex> lock(gateMutex_);
    if (gateClosed_) return false;
    ++inflight_;
    return true;
}

void Peer::leaveGate() {
    {
        std::lock_guard<std::mutex> lock(gateMutex_);
        --inflight_;
    }
    gateCondition_.notify_all();
}

template <typename Body>
void Peer::dispatch(Body &&body) {
    GateEntry entry(*this);
    if (entry) body();
}

// ---- 创建 ----------------------------------------------------------------------------------------

Peer::Peer(Key, int role, bool relayOnly, const gorc_peer_callbacks &callbacks, void *user)
    : role_(role), relayOnly_(relayOnly), callbacks_(callbacks), user_(user), receiverCounters_(std::make_shared<video::ReceiverCounters>()) {}

Peer::~Peer() = default;

int Peer::create(const gorc_peer_config &config, const gorc_peer_callbacks &callbacks, void *user,
                 std::shared_ptr<Peer> &out) {
    if (config.role != GORC_PEER_ROLE_CONTROLLER && config.role != GORC_PEER_ROLE_CONTROLLED) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    if (config.ice_transport_policy != GORC_ICE_POLICY_ALL && config.ice_transport_policy != GORC_ICE_POLICY_RELAY) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    if (config.channel_count > kMaxChannels || (config.channel_count > 0 && config.channels == nullptr)) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    if (config.ice_server_count > 0 && config.ice_servers == nullptr) return GORC_ERR_INVALID_ARGUMENT;

    std::vector<gorc_channel_spec> channels;
    std::vector<std::string> labels;
    std::set<int> ids;
    for (size_t i = 0; i < config.channel_count; ++i) {
        const gorc_channel_spec &spec = config.channels[i];
        if (spec.id < 0 || spec.id > kMaxChannelId || !ids.insert(spec.id).second) return GORC_ERR_INVALID_ARGUMENT;
        channels.push_back(spec);
        labels.emplace_back(spec.label != nullptr ? spec.label : "");
    }

    prepareTransport();
    rtc::Configuration configuration;
    for (size_t i = 0; i < config.ice_server_count; ++i) {
        const gorc_ice_server &server = config.ice_servers[i];
        if (server.url == nullptr) return GORC_ERR_INVALID_ARGUMENT;
        try {
            rtc::IceServer iceServer(server.url);
            if (server.username != nullptr) iceServer.username = server.username;
            if (server.credential != nullptr) iceServer.password = server.credential;
            configuration.iceServers.push_back(std::move(iceServer));
        } catch (const std::exception &) {
            // 异常消息里带着服务器地址，不写进日志。
            log::warn(kTag, "ICE 服务器地址格式不对（第 " + std::to_string(i + 1) + " 个）");
            return GORC_ERR_INVALID_ARGUMENT;
        }
    }
    if (config.bind_address != nullptr && config.bind_address[0] != '\0') {
        configuration.bindAddress = std::string(config.bind_address);
    }
    const bool relayOnly = config.ice_transport_policy == GORC_ICE_POLICY_RELAY;
    configuration.iceTransportPolicy = relayOnly ? rtc::TransportPolicy::Relay : rtc::TransportPolicy::All;
    // docs/03 §6.6：每个连接一张一次性 ECDSA P-256 证书（libdatachannel 为每个 PeerConnection 生成）。
    configuration.certificateType = rtc::CertificateType::Ecdsa;
    configuration.disableAutoNegotiation = true;

    auto peer = std::make_shared<Peer>(Key(), config.role, relayOnly, callbacks, user);
    peer->initialize(configuration, channels, labels);
    log::info(kTag, std::string("已创建对端连接（") + roleName(config.role) + "，数据通道 " +
                        std::to_string(channels.size()) + " 条，ICE 服务器 " +
                        std::to_string(configuration.iceServers.size()) + " 个" + (relayOnly ? "，强制中继" : "") + "）");
    out = std::move(peer);
    return GORC_OK;
}

void Peer::initialize(const rtc::Configuration &configuration, const std::vector<gorc_channel_spec> &channels,
                      const std::vector<std::string> &labels) {
    pc_ = std::make_shared<rtc::PeerConnection>(configuration);
    std::weak_ptr<Peer> weak = weak_from_this();

    pc_->onLocalCandidate([weak](rtc::Candidate candidate) {
        auto self = weak.lock();
        if (!self) return;
        if (self->relayOnly_ && candidate.type() == rtc::Candidate::Type::Relayed) {
            GateEntry entry(*self);
            if (entry && candidate.address()) self->onOwnRelay(*candidate.address());
        }
        const std::string line = candidate.candidate();
        const std::string mid = candidate.mid();
        self->dispatch([&] {
            if (self->callbacks_.on_local_candidate != nullptr) {
                self->callbacks_.on_local_candidate(self->user_, line.c_str(), mid.c_str());
            }
        });
    });
    pc_->onStateChange([weak](rtc::PeerConnection::State state) {
        if (auto self = weak.lock()) self->onStateChange(state);
    });

    for (size_t i = 0; i < channels.size(); ++i) {
        const gorc_channel_spec &spec = channels[i];
        rtc::DataChannelInit init;
        init.negotiated = true;
        init.id = static_cast<uint16_t>(spec.id);
        init.reliability.unordered = spec.ordered == 0;
        if (spec.max_retransmits >= 0) init.reliability.maxRetransmits = static_cast<unsigned int>(spec.max_retransmits);
        auto channel = pc_->createDataChannel(labels[i], init);
        const int id = spec.id;
        channel->onOpen([weak, id] {
            auto self = weak.lock();
            if (!self) return;
            self->dispatch([&] {
                if (self->callbacks_.on_channel_open != nullptr) self->callbacks_.on_channel_open(self->user_, id);
            });
        });
        channel->onClosed([weak, id] {
            auto self = weak.lock();
            if (!self) return;
            self->dispatch([&] {
                if (self->callbacks_.on_channel_closed != nullptr) self->callbacks_.on_channel_closed(self->user_, id);
            });
        });
        channel->onMessage(
            [weak, id](rtc::binary data) {
                auto self = weak.lock();
                if (!self) return;
                self->dispatch([&] {
                    if (self->callbacks_.on_channel_message != nullptr) {
                        self->callbacks_.on_channel_message(self->user_, id, reinterpret_cast<const uint8_t *>(data.data()),
                                                            data.size(), 1);
                    }
                });
            },
            [weak, id](std::string text) {
                auto self = weak.lock();
                if (!self) return;
                self->dispatch([&] {
                    if (self->callbacks_.on_channel_message != nullptr) {
                        self->callbacks_.on_channel_message(self->user_, id, reinterpret_cast<const uint8_t *>(text.data()),
                                                            text.size(), 0);
                    }
                });
            });
        channels_.emplace(id, std::move(channel));
    }

    if (role_ == GORC_PEER_ROLE_CONTROLLER) {
        addReceiveTrack();
    } else {
        // 被控端的视频轨来自 offer：setRemoteDescription 期间同步回调，这里只记下，答复前再配置。
        // 按媒体类型认而不按 mid：原生主控端的 mid 是 "video"，浏览器（Web 主控端，B8）按顺序编号为 "0"、"1"。
        // 只取第一条视频轨，offer 里多出来的视频轨不配置发送链（answer 里随之不收不发）。
        pc_->onTrack([weak](std::shared_ptr<rtc::Track> track) {
            auto self = weak.lock();
            if (!self) return;
            const std::string type = track->description().type();
            std::lock_guard<std::mutex> lock(self->mutex_);
            if (type == "video" && !self->videoTrack_) self->videoTrack_ = std::move(track);
            else if (type == "audio" && !self->audioTrack_) self->audioTrack_ = std::move(track);
        });
    }
}

// 主控端：recvonly 的 H.264 轨，排序、补包、组帧（rtp/frame_assembler.hpp）后交给渲染器；RtcpReceivingSession 负责接收报告，
// 以及解码器自己要关键帧时的 PLI。
void Peer::addReceiveTrack() {
    rtc::Description::Video video(kVideoMid, rtc::Description::Direction::RecvOnly);
    video.addH264Codec(kH264HighPayloadType, std::string(kH264HighFmtp));
    video.addH264Codec(kH264BaselinePayloadType, std::string(kH264BaselineFmtp));
    video.addExtMap(rtc::Description::Entry::ExtMap(kAbsCaptureTimeId, kAbsCaptureTimeUri));
    video.addExtMap(rtc::Description::Entry::ExtMap(kTwccId, rtp::kTwccUri));
    for (const int payloadType : {kH264HighPayloadType, kH264BaselinePayloadType}) video.rtpMap(payloadType)->addFeedback(kTwccFeedback);
    auto track = pc_->addTrack(video);
    auto receiveHandler = std::make_shared<rtp::VideoReceiveHandler>(kTwccId);
    track->setMediaHandler(receiveHandler);
    track->chainMediaHandler(std::make_shared<rtc::RtcpReceivingSession>());
    // 接收方向上链尾的处理器最先看到包：在组帧之前读出采集时刻。
    auto captureTimes = std::make_shared<AbsCaptureTimeReader>(kAbsCaptureTimeId);
    track->chainMediaHandler(captureTimes);
    std::weak_ptr<Peer> weak = weak_from_this();
    track->onFrame([weak, captureTimes](rtc::binary data, rtc::FrameInfo info) {
        if (auto self = weak.lock()) self->onVideoFrame(std::move(data), captureTimes->take(info.timestamp));
    });
    track->onOpen([] { log::info(kTag, "视频轨已打开（接收）"); });
    std::lock_guard<std::mutex> lock(mutex_);
    videoTrack_ = std::move(track);
    receiveHandler_ = std::move(receiveHandler);
}

// 被控端：只保留选中的 H.264 负载类型，声明自己的 SSRC，并挂上发送链。
void Peer::configureSendTrack() {
    std::shared_ptr<rtc::Track> track;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        track = videoTrack_;
    }
    if (!track) {
        log::warn(kTag, "offer 里没有视频轨，只建立数据通道");
        return;
    }
    auto media = track->description();
    std::optional<int> chosen;
    for (int payloadType : media.payloadTypes()) {
        const auto *map = media.rtpMap(payloadType);
        if (map == nullptr || !equalsIgnoreCase(map->format, "H264")) continue;
        const bool nonInterleaved = std::any_of(map->fmtps.begin(), map->fmtps.end(), [](const std::string &fmtp) {
            return fmtp.find("packetization-mode=1") != std::string::npos;
        });
        if (nonInterleaved) {
            chosen = payloadType;
            break;
        }
    }
    if (!chosen) {
        log::warn(kTag, "offer 的视频轨没有可用的 H.264（packetization-mode=1），拒绝该轨");
        media.markRemoved();
        track->setDescription(std::move(media));
        return;
    }
    for (int payloadType : media.payloadTypes()) {
        if (payloadType != *chosen) media.removeRtpMap(payloadType);
    }
    // 主控端 offer 里有 abs-capture-time 才写（旧版本没有）；answer 沿用 offer 的扩展 id。
    std::optional<uint8_t> absCaptureTimeId;
    std::optional<uint8_t> twccId;
    for (int id : media.extIds()) {
        if (id < 1 || id > 14) continue;
        if (media.extMap(id)->uri == kAbsCaptureTimeUri) absCaptureTimeId = static_cast<uint8_t>(id);
        if (media.extMap(id)->uri == rtp::kTwccUri) twccId = static_cast<uint8_t>(id);
    }
    // 两者缺一都不能用：只有扩展没有反馈，等于白占带宽。
    if (!media.rtpMap(*chosen)->hasFeedback(kTwccFeedback)) twccId.reset();
    const uint32_t ssrc = randomSsrc();
    const std::string cname = "gorc";
    media.addSSRC(ssrc, cname, std::string("gorc-stream"), std::string("gorc-video"));
    track->setDescription(std::move(media));

    auto rtpConfig =
        std::make_shared<rtc::RtpPacketizationConfig>(ssrc, cname, static_cast<uint8_t>(*chosen),
                                                      rtc::H264RtpPacketizer::ClockRate);
    if (absCaptureTimeId) rtpConfig->absCaptureTimeId = *absCaptureTimeId;
    track->setMediaHandler(std::make_shared<rtc::H264RtpPacketizer>(rtc::NalUnit::Separator::StartSequence, rtpConfig));
    track->chainMediaHandler(std::make_shared<rtc::RtcpSrReporter>(rtpConfig));
    std::weak_ptr<Peer> weak = weak_from_this();
    // 链尾：打包好的包在这里排队，匀速发出；NACK、关键帧请求与传输层反馈也由它处理。
    auto sendHandler = std::make_shared<rtp::VideoSendHandler>(
        twccId, rtp::VideoSendHandler::Callbacks{[weak](int kbps) {
                                                     if (auto self = weak.lock()) self->limitSourceBitrate(kbps);
                                                 },
                                                 [weak] {
                                                     if (auto self = weak.lock()) self->requestSourceKeyframe();
                                                 }});
    track->chainMediaHandler(sendHandler);
    {
        std::lock_guard<std::mutex> lock(mutex_);
        sendHandler_ = sendHandler;
        sendHandler_->setTarget(senderOptions_.bitrateKbps);
    }
    // 视频源可能早于轨道打开就开始编码，那之前的帧都被丢掉了：打开时立即补一个关键帧。
    track->onOpen([weak] {
        log::info(kTag, "视频轨已打开（发送）");
        if (auto self = weak.lock()) self->requestSourceKeyframe();
    });
    log::info(kTag, "视频发送：H.264，负载类型 " + std::to_string(*chosen) +
                        (rtpConfig->absCaptureTimeId > 0 ? "，带采集时刻" : "，对端不收采集时刻") +
                        (twccId ? "，带宽自适应" : "，对端不回传输反馈，按链路类型假定带宽"));
}

// ---- 声音（ADR-045）--------------------------------------------------------------------------------

int Peer::enableAudio() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (localDescriptionSet_ || remoteDescriptionSet_) return GORC_ERR_INVALID_STATE;
        if (audioEnabled_) return GORC_OK;
        audioEnabled_ = true;
    }
    if (role_ == GORC_PEER_ROLE_CONTROLLER) addAudioReceiveTrack();
    return GORC_OK;
}

void Peer::addAudioReceiveTrack() {
    auto receiver = std::make_shared<audio::AudioReceiver>();
    rtc::Description::Audio media(kAudioMid, rtc::Description::Direction::RecvOnly);
    media.addOpusCodec(kOpusPayloadType, std::string(kOpusFmtp));
    auto track = pc_->addTrack(media);
    track->setMediaHandler(std::make_shared<rtp::AudioReceiveHandler>(receiver));
    track->chainMediaHandler(std::make_shared<rtc::RtcpReceivingSession>());
    std::lock_guard<std::mutex> lock(mutex_);
    audioTrack_ = std::move(track);
    audioReceiver_ = std::move(receiver);
}

// 被控端：没有授予声音时拒绝这条轨；offer 里没有（旧版本、没有申请）就什么也不做。
void Peer::configureAudioSendTrack() {
    std::shared_ptr<rtc::Track> track;
    bool enabled = false;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        track = audioTrack_;
        enabled = audioEnabled_;
    }
    if (!track) return;
    auto media = track->description();
    std::optional<int> chosen;
    for (int payloadType : media.payloadTypes()) {
        const auto *map = media.rtpMap(payloadType);
        if (map != nullptr && equalsIgnoreCase(map->format, "opus") && !chosen) chosen = payloadType;
    }
    if (!enabled || !chosen) {
        media.markRemoved();
        track->setDescription(std::move(media));
        std::lock_guard<std::mutex> lock(mutex_);
        audioTrack_.reset();
        return;
    }
    for (int payloadType : media.payloadTypes()) {
        if (payloadType != *chosen) media.removeRtpMap(payloadType);
    }
    auto *map = media.rtpMap(*chosen);
    map->fmtps.assign(1, kOpusFmtp);
    const uint32_t ssrc = randomSsrc();
    const std::string cname = "gorc";
    media.addSSRC(ssrc, cname, std::string("gorc-stream"), std::string("gorc-audio"));
    track->setDescription(std::move(media));
    auto rtpConfig = std::make_shared<rtc::RtpPacketizationConfig>(ssrc, cname, static_cast<uint8_t>(*chosen),
                                                                   rtc::OpusRtpPacketizer::DefaultClockRate);
    track->setMediaHandler(std::make_shared<rtc::OpusRtpPacketizer>(rtpConfig));
    track->chainMediaHandler(std::make_shared<rtc::RtcpSrReporter>(rtpConfig));
}

int Peer::startAudioSender(bool tone) {
    if (role_ != GORC_PEER_ROLE_CONTROLLED) return GORC_ERR_INVALID_STATE;
    std::lock_guard<std::mutex> audioLock(audioMutex_);
    if (audioSource_) return GORC_OK;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!audioTrack_) return GORC_ERR_NOT_FOUND;
    }
    std::weak_ptr<Peer> weak = weak_from_this();
    auto sender = std::make_shared<audio::AudioSender>([weak](std::vector<std::byte> &&packet, uint32_t timestamp) {
        if (auto self = weak.lock()) self->sendAudio(std::move(packet), timestamp);
    });
    if (!sender->ready()) return GORC_ERR_INTERNAL;
    const auto onAudio = [sender](const float *interleaved, size_t frames, int64_t captureMicros) {
        sender->push(interleaved, frames, captureMicros);
    };
    std::unique_ptr<audio::AudioSource> source;
    if (tone) {
        source = audio::startTone(onAudio);
    } else if (const int result = audio::startCapture(onAudio, source); result != GORC_OK) {
        return result;
    }
    audioSender_ = std::move(sender);
    audioSource_ = std::move(source);
    log::info(kTag, "声音发送已开始");
    return GORC_OK;
}

int Peer::stopAudioSender() {
    std::lock_guard<std::mutex> audioLock(audioMutex_);
    if (!audioSource_) return GORC_OK;
    audioSource_.reset();  // 返回后采集线程不再调用 audioSender_
    audioSender_.reset();
    log::info(kTag, "声音发送已停止，共 " + std::to_string(audioPacketsSent_.load()) + " 个包");
    return GORC_OK;
}

void Peer::sendAudio(std::vector<std::byte> &&packet, uint32_t timestamp) {
    std::shared_ptr<rtc::Track> track;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        track = audioTrack_;
    }
    if (!track || !track->isOpen()) return;
    try {
        track->sendFrame(std::move(packet), rtc::FrameInfo(timestamp));
        ++audioPacketsSent_;
    } catch (const std::exception &) {
        // 连接正在关闭：丢掉这一帧。
    }
}

int Peer::startAudioReceiver(bool discard) {
    if (role_ != GORC_PEER_ROLE_CONTROLLER) return GORC_ERR_INVALID_STATE;
    std::lock_guard<std::mutex> audioLock(audioMutex_);
    if (audioSink_) return GORC_OK;
    auto receiver = audioReceiver_;
    if (!receiver || !receiver->ready()) return GORC_ERR_NOT_FOUND;
    const auto render = [receiver](float *out, size_t frames) { receiver->render(out, frames); };
    if (discard) {
        audioSink_ = audio::startDiscard(render);
        return GORC_OK;
    }
    const int result = audio::startPlayback(render, audioSink_);
    if (result == GORC_OK) log::info(kTag, "声音播放已开始");
    return result;
}

int Peer::stopAudioReceiver() {
    std::lock_guard<std::mutex> audioLock(audioMutex_);
    if (!audioSink_) return GORC_OK;
    audioSink_.reset();
    const auto stats = audioReceiver_->stats();
    log::info(kTag, "声音播放已停止：收到 " + std::to_string(stats.received) + " 个包，丢 " + std::to_string(stats.lost) + "，晚到 " +
                        std::to_string(stats.late) + "，补 " + std::to_string(stats.concealed) + " 帧，断过 " +
                        std::to_string(stats.underruns) + " 次");
    return GORC_OK;
}

void Peer::audioStats(gorc_audio_stats &out) {
    out = {};
    out.packets_sent = audioPacketsSent_.load();
    if (!audioReceiver_) return;
    const auto stats = audioReceiver_->stats();
    out.packets_received = stats.received;
    out.packets_lost = stats.lost;
    out.frames_concealed = stats.concealed;
    out.buffer_ms = stats.queuedFrames * 10;
    out.peak_permille = static_cast<int>(std::min(1.0f, audioReceiver_->takePeak()) * 1000);
}

// ---- 信令 ----------------------------------------------------------------------------------------

int Peer::createOffer(std::string &sdp) {
    if (role_ != GORC_PEER_ROLE_CONTROLLER) return GORC_ERR_INVALID_STATE;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (localDescriptionSet_) return GORC_ERR_INVALID_STATE;
        localDescriptionSet_ = true;
    }
    pc_->setLocalDescription(rtc::Description::Type::Offer);
    auto description = pc_->localDescription();
    if (!description) return GORC_ERR_INTERNAL;
    sdp = std::string(*description);
    log::info(kTag, "已生成 offer");
    return GORC_OK;
}

int Peer::createAnswer(const std::string &offer, std::string &sdp) {
    if (role_ != GORC_PEER_ROLE_CONTROLLED) return GORC_ERR_INVALID_STATE;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (remoteDescriptionSet_) return GORC_ERR_INVALID_STATE;
    }
    std::optional<rtc::Description> description;
    if (!parseDescription(offer, rtc::Description::Type::Offer, description)) return GORC_ERR_INVALID_ARGUMENT;
    applyRemoteDescription(std::move(*description));
    configureSendTrack();
    configureAudioSendTrack();
    {
        std::lock_guard<std::mutex> lock(mutex_);
        localDescriptionSet_ = true;
    }
    pc_->setLocalDescription(rtc::Description::Type::Answer);
    auto answer = pc_->localDescription();
    if (!answer) return GORC_ERR_INTERNAL;
    sdp = std::string(*answer);
    log::info(kTag, "已生成 answer");
    return GORC_OK;
}

int Peer::setRemoteAnswer(const std::string &answer) {
    if (role_ != GORC_PEER_ROLE_CONTROLLER) return GORC_ERR_INVALID_STATE;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!localDescriptionSet_ || remoteDescriptionSet_) return GORC_ERR_INVALID_STATE;
    }
    std::optional<rtc::Description> description;
    if (!parseDescription(answer, rtc::Description::Type::Answer, description)) return GORC_ERR_INVALID_ARGUMENT;
    applyRemoteDescription(std::move(*description));
    log::info(kTag, "已设置 answer");
    return GORC_OK;
}

// 设置远端描述，再补上之前暂存的候选：对端的候选经同一条加密通道到达，但可能先于 offer/answer 被处理。
void Peer::applyRemoteDescription(rtc::Description description) {
    // SDP 里夹带的候选会直接进 ICE，强制中继时要先拿出来，和单独发来的一样过一遍。
    std::vector<rtc::Candidate> embedded;
    if (relayOnly_) embedded = description.extractCandidates();
    pc_->setRemoteDescription(std::move(description));
    std::vector<rtc::Candidate> pending;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        remoteDescriptionSet_ = true;
        pending.swap(pendingCandidates_);
    }
    for (auto &candidate : embedded) offerRemoteCandidate(std::move(candidate));
    for (auto &candidate : pending) offerRemoteCandidate(std::move(candidate));
}

void Peer::offerRemoteCandidate(rtc::Candidate candidate) {
    if (relayOnly_) {
        candidate.resolve(rtc::Candidate::ResolveMode::Simple);  // 只认数字地址，不去解析域名
        const bool relayed = candidate.type() == rtc::Candidate::Type::Relayed;
        std::lock_guard<std::mutex> lock(mutex_);
        switch (relayGate_.check(relayed, candidate.address())) {
            case RelayOnly::Verdict::ACCEPT:
                break;
            case RelayOnly::Verdict::DROP:
                return;
            case RelayOnly::Verdict::WAIT:
                if (awaitingRelay_.size() < 64) awaitingRelay_.push_back(std::move(candidate));
                return;
        }
    }
    pc_->addRemoteCandidate(std::move(candidate));
    // 对方的连通性检查可能比它的候选先到：连上时认不出类型的，现在再认一次。
    bool resolvePath = false;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        ++remoteCandidates_;
        resolvePath = connected_ && remoteTypeUnresolved_;
    }
    if (resolvePath) {
        GateEntry entry(*this);
        if (entry) reportPath();
    }
}

void Peer::onOwnRelay(const std::string &address) {
    std::vector<rtc::Candidate> waiting;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        relayGate_.addOwn(address);
        waiting.swap(awaitingRelay_);
    }
    for (auto &candidate : waiting) offerRemoteCandidate(std::move(candidate));
}

int Peer::addRemoteCandidate(const std::string &candidate, const std::string &mid) {
    if (candidate.empty()) return GORC_OK;  // 对端收集结束；libjuice 不需要显式的结束标记
    std::optional<rtc::Candidate> parsedCandidate;
    try {
        parsedCandidate.emplace(candidate, mid);
    } catch (const std::exception &) {
        log::warn(kTag, "无法解析对端的候选");  // 不记原文：候选里有完整地址
        return GORC_ERR_INVALID_ARGUMENT;
    }
    rtc::Candidate parsed = std::move(*parsedCandidate);
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!remoteDescriptionSet_) {
            // 上限防止对端在 answer 之前灌入大量候选。
            if (pendingCandidates_.size() >= 64) return GORC_ERR_INVALID_STATE;
            pendingCandidates_.push_back(std::move(parsed));
            return GORC_OK;
        }
    }
    offerRemoteCandidate(std::move(parsed));
    return GORC_OK;
}

int Peer::remoteFingerprint(std::string &out) {
    const auto fingerprint = pc_->remoteFingerprint();
    if (fingerprint.value.empty()) return GORC_ERR_NOT_FOUND;
    out = rtc::CertificateFingerprint::AlgorithmIdentifier(fingerprint.algorithm) + " " + fingerprint.value;
    return GORC_OK;
}

void Peer::onStateChange(rtc::PeerConnection::State state) {
    GateEntry entry(*this);
    if (!entry) return;
    const int mapped = toPeerState(state);
    log::info(kTag, std::string("连接状态：") + stateName(mapped));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        connected_ = state == rtc::PeerConnection::State::Connected;
        if (!connected_) reportedPath_.reset();
    }
    if (callbacks_.on_state_changed != nullptr) callbacks_.on_state_changed(user_, mapped);
    if (state == rtc::PeerConnection::State::Connected) reportPath();
}

// 选中候选对的链路类型（docs/02 §5.1）；prflx 按 resolveCandidateType 还原。对方的候选晚到时再报一次。
void Peer::reportPath() {
    // 读候选与记下“还没认出来”之间，对方的候选可能正好在别的线程上加进来：那边看不到标记，这边又没读到它，之后没有人再更正。
    // 所以记下结果时发现有新来的，就重新读一遍。
    uint64_t seen = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        seen = remoteCandidates_;
    }
    while (!reportPath(seen)) {
    }
}

bool Peer::reportPath(uint64_t &seen) {
    rtc::Candidate local;
    rtc::Candidate remote;
    if (!pc_->getSelectedCandidatePair(&local, &remote)) return true;
    const auto localDescription = pc_->localDescription();
    const auto remoteDescription = pc_->remoteDescription();
    const rtc::Candidate::Type localType =
        localDescription ? resolveCandidateType(local, localDescription->candidates()) : local.type();
    const rtc::Candidate::Type remoteType =
        remoteDescription ? resolveCandidateType(remote, remoteDescription->candidates()) : remote.type();
    const int path = pathOf(localType, remoteType);
    int initialLimit = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!connected_) return true;
        remoteTypeUnresolved_ = remoteType == rtc::Candidate::Type::PeerReflexive;
        if (remoteTypeUnresolved_ && seen != remoteCandidates_) {
            seen = remoteCandidates_;
            return false;
        }
        if (reportedPath_ == path) return true;
        reportedPath_ = path;
        if (sendHandler_) {
            const LinkBandwidth &bandwidth =
                path == GORC_PATH_LAN_DIRECT ? kLanBandwidth : path == GORC_PATH_P2P ? kP2pBandwidth : kRelayBandwidth;
            sendHandler_->setLink(path == GORC_PATH_LAN_DIRECT, bandwidth.startKbps, bandwidth.maxKbps);
            initialLimit = bandwidth.startKbps;
        }
    }
    if (initialLimit > 0) limitSourceBitrate(initialLimit);
    log::info(kTag, std::string("选中候选对：") + candidateTypeName(localType) + " / " + candidateTypeName(remoteType));
    if (callbacks_.on_path_changed != nullptr) callbacks_.on_path_changed(user_, path);
    return true;
}

// ---- 数据通道 ------------------------------------------------------------------------------------

int Peer::send(int channelId, const std::byte *data, size_t length, bool binary) {
    auto it = channels_.find(channelId);
    if (it == channels_.end()) return GORC_ERR_NOT_FOUND;
    const auto &channel = it->second;
    if (!channel->isOpen()) return GORC_ERR_NOT_CONNECTED;
    if (length > channel->maxMessageSize()) return GORC_ERR_INVALID_ARGUMENT;
    if (binary) {
        channel->send(data, length);
    } else {
        channel->send(std::string(reinterpret_cast<const char *>(data), length));
    }
    return GORC_OK;
}

int Peer::bufferedAmount(int channelId, size_t &out) {
    auto it = channels_.find(channelId);
    if (it == channels_.end()) return GORC_ERR_NOT_FOUND;
    out = it->second->bufferedAmount();
    return GORC_OK;
}

// ---- 视频发送 ------------------------------------------------------------------------------------

int Peer::startVideoSender(const video::SenderOptions &requested) {
    video::SenderOptions options = requested;
    if (role_ != GORC_PEER_ROLE_CONTROLLED) return GORC_ERR_INVALID_STATE;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (source_) return GORC_ERR_INVALID_STATE;
    }
    // 会话中途才开始推流（用户晚一步允许共享屏幕、切换显示器）：起始码率就不超过已知的带宽。
    gorc_network_state network{};
    if (networkState(network) == GORC_OK) {
        options.bitrateKbps = std::min(options.bitrateKbps, static_cast<int>(network.available_kbps * kBandwidthHeadroom));
    }
    std::weak_ptr<Peer> weak = weak_from_this();
    std::unique_ptr<video::EncodedVideoSource> source;
    const int result = video::startVideoSource(
        options,
        [weak](std::vector<std::byte> &&frame, double timestampSeconds, bool keyframe) {
            if (auto self = weak.lock()) self->sendVideoFrame(std::move(frame), timestampSeconds, keyframe);
        },
        source);
    if (result != GORC_OK) return result;
    std::unique_ptr<video::EncodedVideoSource> raced;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (source_) {
            raced = std::move(source);  // 并发的两次 start：保留先到的，后来的停掉
        } else {
            source_ = std::move(source);
            senderOptions_ = options;
        }
    }
    if (raced) {
        raced->stop();
        return GORC_ERR_INVALID_STATE;
    }
    log::info(kTag, "视频发送已开始（" + std::to_string(options.fps) + " fps，长边 ≤ " +
                        std::to_string(options.maxLongSide) + "，" + std::to_string(options.bitrateKbps) + " kbps）");
    return GORC_OK;
}

int Peer::stopVideoSender() {
    std::unique_ptr<video::EncodedVideoSource> source;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        source = std::move(source_);
    }
    if (source) {
        source->stop();
        log::info(kTag, "视频发送已停止（共 " + std::to_string(framesSent_.load()) + " 帧）");
    }
    return GORC_OK;
}

int Peer::requestKeyframe() {
    requestSourceKeyframe();
    return GORC_OK;
}

int Peer::setVideoSenderTarget(int maxLongSide, int fps, int bitrateKbps) {
    video::SenderOptions options;
    bool levelChanged = false;
    {
        // 视频源的 configure 只记下参数、不阻塞，可以在锁内调用；这样与 stopVideoSender 不会交错。
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) return GORC_ERR_INVALID_STATE;
        levelChanged = (maxLongSide > 0 && maxLongSide != senderOptions_.maxLongSide) || (fps > 0 && fps != senderOptions_.fps);
        if (maxLongSide > 0) senderOptions_.maxLongSide = maxLongSide;
        if (fps > 0) senderOptions_.fps = fps;
        if (bitrateKbps > 0) senderOptions_.bitrateKbps = bitrateKbps;
        options = senderOptions_;
        source_->configure(options);
        if (sendHandler_) sendHandler_->setTarget(options.bitrateKbps);
    }
    if (!levelChanged) return GORC_OK;  // 码率随带宽估计每秒可能调好几次，不逐次记
    log::info(kTag, "视频发送目标：长边 ≤ " + std::to_string(options.maxLongSide) + "，" + std::to_string(options.fps) +
                        " fps，" + std::to_string(options.bitrateKbps) + " kbps");
    return GORC_OK;
}

int Peer::selectVideoSenderDisplay(int64_t displayId) {
    int result = GORC_OK;
    {
        // 视频源的 selectDisplay 只检查显示器并投递切换，不阻塞，可以在锁内调用。
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) return GORC_ERR_INVALID_STATE;
        result = source_->selectDisplay(displayId);
    }
    if (result == GORC_OK) log::info(kTag, "视频发送改为采集另一块显示器");
    return result;
}

int Peer::showVideoSenderCursor(bool show) {
    {
        // 与 setVideoSenderTarget 相同：configure 只记下参数、不阻塞，可以在锁内调用。
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) return GORC_ERR_INVALID_STATE;
        if (senderOptions_.showCursor == show) return GORC_OK;
        senderOptions_.showCursor = show;
        source_->configure(senderOptions_);
    }
    log::info(kTag, show ? "光标画进画面" : "光标不再画进画面（主控端本地绘制）");
    return GORC_OK;
}

int Peer::videoSenderState(gorc_video_sender_state &out) {
    video::SenderState state;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) return GORC_ERR_INVALID_STATE;
        state = source_->state();
    }
    out.source_width = state.sourceWidth;
    out.source_height = state.sourceHeight;
    out.refresh_rate = state.refreshRate;
    out.width = state.width;
    out.height = state.height;
    out.fps = state.fps;
    out.bitrate_kbps = state.bitrateKbps;
    return GORC_OK;
}

// 估计带宽下降时立即压低编码码率：画质控制器（Kotlin）最多要等 200 ms 才算出新的尺寸与帧率，这期间多编出来的都会排队变成延迟。
// 只降不升，升由画质控制器决定。
void Peer::limitSourceBitrate(int availableKbps) {
    const int limit = static_cast<int>(availableKbps * kBandwidthHeadroom);
    std::lock_guard<std::mutex> lock(mutex_);
    if (!source_ || senderOptions_.bitrateKbps <= limit) return;
    senderOptions_.bitrateKbps = limit;
    source_->configure(senderOptions_);
    if (sendHandler_) sendHandler_->setTarget(limit);
}

int Peer::networkState(gorc_network_state &out) {
    std::shared_ptr<rtp::VideoSendHandler> handler;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        handler = sendHandler_;
    }
    if (!handler) return GORC_ERR_INVALID_STATE;
    const rtp::VideoSendHandler::Network network = handler->network();
    if (!network.valid) return GORC_ERR_NOT_FOUND;
    out.available_kbps = network.availableKbps;
    out.rtt_ms = network.rttMs;
    out.loss_permille = static_cast<int>(network.lossRate * 1000 + 0.5);
    return GORC_OK;
}

void Peer::requestSourceKeyframe() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (source_) source_->requestKeyframe();
}

void Peer::sendVideoFrame(std::vector<std::byte> &&frame, double timestampSeconds, bool keyframe) {
    encodeLatency_.record(clock::secondsToMicros(timestampSeconds));
    std::shared_ptr<rtc::Track> track;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        track = videoTrack_;
    }
    // 轨道打开前（ICE/DTLS 未完成）编出的帧直接丢弃，打开时会补关键帧。
    if (!track || !track->isOpen()) return;
    std::lock_guard<std::mutex> lock(sendMutex_);
    // RTP 时间戳从 0 附近开始：单调时钟的绝对秒数乘以 90 kHz 会超出 32 位。
    if (!firstFrameTimestamp_) firstFrameTimestamp_ = timestampSeconds;
    rtc::FrameInfo info(std::chrono::duration<double>(std::max(0.0, timestampSeconds - *firstFrameTimestamp_)));
    info.isKeyFrame = keyframe;
    // 采集时刻（引擎单调时钟）：主控端据此统计端到端延迟；对端没有协商该扩展时打包器不写。
    info.absCaptureTimeNtp = clock::microsToNtp(clock::secondsToMicros(timestampSeconds));
    try {
        track->sendFrame(std::move(frame), info);
        framesSent_.fetch_add(1, std::memory_order_relaxed);
        if (keyframe) keyframesSent_.fetch_add(1, std::memory_order_relaxed);
    } catch (const std::exception &error) {
        // 轨道在检查之后关闭等竞态：丢掉这一帧即可，不影响后续。
        log::debug(kTag, std::string("视频帧发送失败：") + error.what());
    }
}

// ---- 视频接收 ------------------------------------------------------------------------------------

int Peer::startVideoReceiver(void *renderTarget) {
    if (role_ != GORC_PEER_ROLE_CONTROLLER) return GORC_ERR_INVALID_STATE;
    // 串行后按调用顺序生效：最后一次调用给的渲染目标就是最终结果。
    std::lock_guard<std::mutex> serial(receiverMutex_);
    video::VideoRenderer *existing = nullptr;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        existing = renderer_.get();
    }
    if (existing != nullptr) {
        // 不持 mutex_ 调用：Android 的更换是同步的，而解码线程请求关键帧时要进 mutex_。
        // renderer_ 只在 receiverMutex_ 下替换或停止，这里持着它，指针一直有效。
        existing->setRenderTarget(renderTarget);
        return GORC_OK;
    }
    std::weak_ptr<Peer> weak = weak_from_this();
    std::unique_ptr<video::VideoRenderer> renderer;
    const int result = video::startVideoRenderer(
        renderTarget,
        [weak] {
            auto self = weak.lock();
            if (!self) return;
            std::shared_ptr<rtc::Track> track;
            {
                std::lock_guard<std::mutex> lock(self->mutex_);
                track = self->videoTrack_;
            }
            try {
                if (track && track->isOpen()) track->requestKeyframe();
            } catch (const std::exception &error) {
                log::debug(kTag, std::string("发送关键帧请求失败：") + error.what());
            }
        },
        receiverCounters_, renderer);
    if (result != GORC_OK) return result;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        renderer_ = std::move(renderer);
    }
    log::info(kTag, renderTarget != nullptr ? "视频接收已开始（渲染到图层）" : "视频接收已开始（只解码）");
    return GORC_OK;
}

int Peer::stopVideoReceiver() {
    std::lock_guard<std::mutex> serial(receiverMutex_);
    std::unique_ptr<video::VideoRenderer> renderer;
    std::shared_ptr<rtp::VideoReceiveHandler> receiveHandler;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        renderer = std::move(renderer_);
        receiveHandler = receiveHandler_;
    }
    if (renderer) {
        renderer->stop();
        const auto recovery = receiveHandler ? receiveHandler->stats() : rtp::FrameAssembler::Stats{};
        log::info(kTag, "视频接收已停止（解码 " + std::to_string(receiverCounters_->framesDecoded.load()) + " 帧；请求重传 " +
                            std::to_string(recovery.requested) + " 个包，补上 " + std::to_string(recovery.recovered) +
                            " 个，放弃等待 " + std::to_string(recovery.abandoned) + " 次）");
    }
    return GORC_OK;
}

void Peer::onVideoFrame(rtc::binary &&frame, int64_t captureMicros) {
    receiverCounters_->framesReceived.fetch_add(1, std::memory_order_relaxed);
    receiverCounters_->bytesReceived.fetch_add(frame.size(), std::memory_order_relaxed);
    std::lock_guard<std::mutex> lock(mutex_);
    if (renderer_) renderer_->submit(std::move(frame), captureMicros);
}

void Peer::videoLatency(gorc_video_latency &out) {
    int count = 0;
    int64_t p50 = 0;
    int64_t p95 = 0;
    receiverCounters_->latency.percentiles(count, p50, p95);
    out.samples = count;
    out.p50_us = p50;
    out.p95_us = p95;
}

Peer::VideoDetails Peer::videoDetails() {
    VideoDetails details;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (source_) details.encoder = source_->state().encoder;
    }
    int count = 0;
    int64_t p50 = 0;
    int64_t p95 = 0;
    encodeLatency_.percentiles(count, p50, p95);
    if (count > 0) details.encoderMicros = static_cast<int>(std::clamp<int64_t>(p50, 0, 10'000'000));
    details.decoder = receiverCounters_->decoder();
    details.bytesReceived = receiverCounters_->bytesReceived.load();
    return details;
}

void Peer::videoStats(gorc_video_stats &out) {
    out.frames_sent = framesSent_.load();
    out.keyframes_sent = keyframesSent_.load();
    out.frames_received = receiverCounters_->framesReceived.load();
    out.frames_decoded = receiverCounters_->framesDecoded.load();
    out.frames_dropped = receiverCounters_->framesDropped.load();
    out.width = receiverCounters_->width.load();
    out.height = receiverCounters_->height.load();
}

// ---- 销毁 ------------------------------------------------------------------------------

void Peer::closeGate() {
    std::unique_lock<std::mutex> lock(gateMutex_);
    gateClosed_ = true;
    // 调用方在本连接的回调里销毁它时，当前线程自己就占着一个在途计数，不能等自己。
    const int self = dispatchingPeer == this ? 1 : 0;
    gateCondition_.wait(lock, [&] { return inflight_ <= self; });
}

void Peer::destroy() {
    closeGate();
    stopVideoSender();
    stopVideoReceiver();
    stopAudioSender();
    stopAudioReceiver();
    for (auto &entry : channels_) entry.second->resetCallbacks();
    std::shared_ptr<rtc::Track> track;
    std::shared_ptr<rtc::Track> audioTrack;
    std::shared_ptr<rtp::VideoSendHandler> sendHandler;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        track.swap(videoTrack_);
        audioTrack.swap(audioTrack_);
        sendHandler.swap(sendHandler_);
    }
    if (sendHandler) sendHandler->stop();  // 不持 mutex_：发送线程的回调要进它
    if (track) track->resetCallbacks();
    if (audioTrack) audioTrack->resetCallbacks();
    pc_->resetCallbacks();
    pc_->close();
    // 在调用方线程上释放 libdatachannel 对象；Peer 本身可能稍后在网络线程上随最后一个回调析构，那时已无重资源。
    track.reset();
    audioTrack.reset();
    channels_.clear();
    pc_.reset();
    log::info(kTag, "对端连接已关闭");
}

}  // namespace gorc::transport
