// 对端连接（engine.h 的 gorc_peer_* / gorc_channel_* / gorc_video_*）：libdatachannel 的 PeerConnection、
// 预协商数据通道与 H.264 视频轨，以及挂在视频轨上的平台视频源 / 渲染器。
#pragma once

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <rtc/rtc.hpp>
#include <string>
#include <vector>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "transport/relay_only.hpp"
#include "video/video_pipeline.hpp"

namespace gorc::rtp {
class VideoReceiveHandler;
class VideoSendHandler;
}

namespace gorc::audio {
class AudioReceiver;
class AudioSender;
}

namespace gorc::transport {

class Peer : public std::enable_shared_from_this<Peer> {
public:
    /** 校验配置并创建连接；失败返回 GORC_ERR_*。 */
    static int create(const gorc_peer_config &config, const gorc_peer_callbacks &callbacks, void *user,
                      std::shared_ptr<Peer> &out);

private:
    // 只有 create 能构造 Key：make_shared 需要公开的构造函数，用私有的 Key 限制调用方。
    struct Key {
        explicit Key() = default;
    };

public:
    Peer(Key, int role, bool relayOnly, const gorc_peer_callbacks &callbacks, void *user);
    ~Peer();
    Peer(const Peer &) = delete;
    Peer &operator=(const Peer &) = delete;

    int createOffer(std::string &sdp);
    int createAnswer(const std::string &offer, std::string &sdp);
    int setRemoteAnswer(const std::string &answer);
    int addRemoteCandidate(const std::string &candidate, const std::string &mid);
    int remoteFingerprint(std::string &out);

    int send(int channelId, const std::byte *data, size_t length, bool binary);
    int bufferedAmount(int channelId, size_t &out);

    int startVideoSender(const video::SenderOptions &options);
    int stopVideoSender();
    int requestKeyframe();
    /** ≤ 0 的参数保持当前值。 */
    int setVideoSenderTarget(int maxLongSide, int fps, int bitrateKbps);
    int videoSenderState(gorc_video_sender_state &out);
    int selectVideoSenderDisplay(int64_t displayId);
    int showVideoSenderCursor(bool show);
    int startVideoReceiver(void *renderTarget);
    int stopVideoReceiver();
    void videoStats(gorc_video_stats &out);
    void videoLatency(gorc_video_latency &out);

    struct VideoDetails {
        video::CodecInfo encoder;
        int encoderMicros = 0;
        video::CodecInfo decoder;
        uint64_t bytesReceived = 0;
    };
    VideoDetails videoDetails();
    /** 被控端：带宽估计；对端还没回反馈（或不支持）返回 GORC_ERR_NOT_FOUND。 */
    int networkState(gorc_network_state &out);

    /** 声音（ADR-045）：交换 SDP 之前调用，这条连接才有音频轨。 */
    int enableAudio();
    int startAudioSender(bool tone);
    int stopAudioSender();
    int startAudioReceiver(bool discard);
    int stopAudioReceiver();
    void audioStats(gorc_audio_stats &out);

    /** 关闭连接、停止视频并等待在途回调结束（回调线程上调用时不等自己）；之后不再有回调。 */
    void destroy();

private:
    void initialize(const rtc::Configuration &configuration, const std::vector<gorc_channel_spec> &channels,
                    const std::vector<std::string> &labels);
    void addReceiveTrack();
    void configureSendTrack();
    void addAudioReceiveTrack();
    void configureAudioSendTrack();
    void sendAudio(std::vector<std::byte> &&packet, uint32_t timestamp);
    void applyRemoteDescription(rtc::Description description);
    /** 把对方的候选交给 ICE；强制中继时先按 [RelayOnly] 取舍，还拿不准的先留着。 */
    void offerRemoteCandidate(rtc::Candidate candidate);
    /** 强制中继：拿到了自己的中继地址，留着的候选可以定了。 */
    void onOwnRelay(const std::string &address);
    void onStateChange(rtc::PeerConnection::State state);
    void reportPath();
    /** 报一次；读的时候又来了新候选、要重读时返回 false，[seen] 改为最新的计数。 */
    bool reportPath(uint64_t &seen);
    void onVideoFrame(rtc::binary &&frame, int64_t captureMicros);
    void sendVideoFrame(std::vector<std::byte> &&frame, double timestampSeconds, bool keyframe);
    void requestSourceKeyframe();
    void limitSourceBitrate(int availableKbps);

    // 回调闸门：gorc_peer_destroy 之后不得再回调调用方，又不能持锁回调（docs/05 §5）。
    // 用在途计数代替锁：destroy 关闸后等计数归零。
    // 回调线程上访问 pc_ 等成员的代码也要先进闸，destroy 才能安全地释放它们。
    class GateEntry;
    bool enterGate();
    void leaveGate();
    template <typename Body>
    void dispatch(Body &&body);
    void closeGate();

    const int role_;
    const bool relayOnly_;
    const gorc_peer_callbacks callbacks_;
    void *const user_;

    std::shared_ptr<rtc::PeerConnection> pc_;
    // 创建后只读：通道在构造时全部建好，之后只查不改。
    std::map<int, std::shared_ptr<rtc::DataChannel>> channels_;

    // 视频接收的开始与停止整段串行：会话层与画面组件会同时调用开始，并发时会各建一个解码器，
    // 后完成的一方再把渲染目标改成自己的（Windows 上窗口被摘掉、画面白屏）。只在这两个入口里持有，先于 mutex_ 加锁。
    std::mutex receiverMutex_;
    std::mutex mutex_;
    bool localDescriptionSet_ = false;
    bool remoteDescriptionSet_ = false;
    std::vector<rtc::Candidate> pendingCandidates_;
    RelayOnly relayGate_;
    std::vector<rtc::Candidate> awaitingRelay_;
    bool connected_ = false;
    std::optional<int> reportedPath_;
    bool remoteTypeUnresolved_ = false;
    uint64_t remoteCandidates_ = 0;  // 加过多少个对方的候选
    std::shared_ptr<rtc::Track> videoTrack_;
    std::shared_ptr<rtp::VideoReceiveHandler> receiveHandler_;  // 只有主控端有
    std::shared_ptr<rtp::VideoSendHandler> sendHandler_;        // 只有被控端有，协商到 H.264 之后
    std::unique_ptr<video::EncodedVideoSource> source_;
    // 当前推流参数：调整时与新值合并后整体交给视频源。
    video::SenderOptions senderOptions_;
    std::unique_ptr<video::VideoRenderer> renderer_;

    // 视频轨发送：编码回调可能来自不同线程，打包器内部的序号不是线程安全的。
    std::mutex sendMutex_;
    std::optional<double> firstFrameTimestamp_;

    std::atomic<uint64_t> framesSent_{0};
    std::atomic<uint64_t> keyframesSent_{0};
    std::shared_ptr<video::ReceiverCounters> receiverCounters_;
    /** 每帧“采集 → 编码完成”：两个时刻都是本机时钟，不需要对齐。 */
    video::LatencyWindow encodeLatency_;

    // 声音。开始与停止整段串行（先于 mutex_ 加锁）：采集、播放的停止要等音频线程，不能持 mutex_ 等。
    std::mutex audioMutex_;
    bool audioEnabled_ = false;                          // mutex_ 保护，协商前写
    std::shared_ptr<rtc::Track> audioTrack_;             // mutex_ 保护
    std::shared_ptr<audio::AudioReceiver> audioReceiver_;  // 主控端加轨时建好，之后只读
    std::shared_ptr<audio::AudioSender> audioSender_;    // audioMutex_ 保护
    std::unique_ptr<audio::AudioSource> audioSource_;    // audioMutex_ 保护
    std::unique_ptr<audio::AudioSink> audioSink_;        // audioMutex_ 保护
    std::atomic<uint64_t> audioPacketsSent_{0};

    std::mutex gateMutex_;
    std::condition_variable gateCondition_;
    bool gateClosed_ = false;
    int inflight_ = 0;
};

}  // namespace gorc::transport
