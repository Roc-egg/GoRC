// 视频发送与接收的平台无关接口（docs/02 §4.1 的 video/send、video/recv）。
//
// 传输层（transport/peer.cpp）只认识“编码好的 Annex-B 帧”：发送端由平台实现采集与硬件编码后交上来，
// 接收端把组好的帧交给平台实现解码与渲染。各平台实现放在 platform/<平台>/，没有实现的平台由
// platform/video_unsupported.cpp 返回 GORC_ERR_NOT_SUPPORTED。
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <vector>

namespace gorc::video {

/** 发送端参数（engine.h 的 gorc_video_sender_config，已填好默认值）。 */
struct SenderOptions {
    int source = 0;  // GORC_VIDEO_SOURCE_*
    int maxLongSide = 1920;
    int fps = 60;
    int bitrateKbps = 12000;
    bool showCursor = true;
};

/** 发送端状态（engine.h 的 gorc_video_sender_state）。 */
struct SenderState {
    int sourceWidth = 0;
    int sourceHeight = 0;
    int refreshRate = 0;
    int width = 0;
    int height = 0;
    int fps = 0;
    int bitrateKbps = 0;
};

/** 系统不报告刷新率时（部分内建屏、虚拟显示器）按 60 Hz 处理。 */
constexpr int kDefaultRefreshRate = 60;

/** 合成测试画面假定的“显示器”：1920×1080 @ 60 Hz，长边上限只会把它缩小。 */
constexpr int kTestPatternWidth = 1920;
constexpr int kTestPatternHeight = 1080;

/**
 * 编码帧出口：Annex-B（00 00 00 01 起始码）的一整帧，关键帧前面带 SPS/PPS；
 * timestampSeconds 为采集时刻（单调时钟秒），决定 RTP 时间戳。在编码器回调线程上调用，不得阻塞。
 */
using EncodedFrameSink = std::function<void(std::vector<std::byte> &&frame, double timestampSeconds, bool keyframe)>;

/** 一个正在运行的“采集 + 编码”源。 */
class EncodedVideoSource {
public:
    virtual ~EncodedVideoSource() = default;
    /** 让下一帧编为关键帧；画面静止时也要尽快重发最后一帧，接收端才能起播。 */
    virtual void requestKeyframe() = 0;
    /**
     * 更改长边上限、帧率、码率与是否画光标（source 不变）。不阻塞：在采集线程上的下一次处理时生效；
     * 尺寸或帧率变化时重建编码器（新编码器的第一帧是带 SPS/PPS 的关键帧），只改码率时直接作用于编码器；
     * 是否画光标变化时按新设置重编当前画面（合成测试画面没有光标，忽略这一项）。
     */
    virtual void configure(const SenderOptions &options) = 0;
    /** 当前状态；尺寸变化在新尺寸的第一帧编码后才体现。 */
    virtual SenderState state() = 0;
    /**
     * 改为采集 displayId（0 为主显示器）。显示器不存在返回 GORC_ERR_NOT_FOUND；否则不阻塞地在采集线程上切换，
     * 之后第一帧为关键帧，[state] 的显示器尺寸与刷新率随之更新。
     */
    virtual int selectDisplay(int64_t displayId) = 0;
    /** 停止采集与编码；返回后不再调用 sink。 */
    virtual void stop() = 0;
};

/** 创建并启动视频源；失败返回 GORC_ERR_*。 */
int startVideoSource(const SenderOptions &options, EncodedFrameSink sink, std::unique_ptr<EncodedVideoSource> &out);

/** 屏幕采集权限（engine.h 的 gorc_screen_capture_permission）。 */
int screenCapturePermission(bool request);

/** 接收端统计；解码器在自己的线程上更新，gorc_video_get_stats 随时读取。 */
struct ReceiverCounters {
    std::atomic<uint64_t> framesReceived{0};
    std::atomic<uint64_t> framesDecoded{0};
    std::atomic<uint64_t> framesDropped{0};
    std::atomic<int> width{0};
    std::atomic<int> height{0};
};

/** 一个正在运行的“解码 + 渲染”器。 */
class VideoRenderer {
public:
    virtual ~VideoRenderer() = default;
    /** 送入组好的一帧（Annex-B）；在网络线程上调用，实现方只入队、不解码。 */
    virtual void submit(std::vector<std::byte> &&frame) = 0;
    /** 更换渲染目标（平台图层），nullptr 表示只解码不显示。 */
    virtual void setRenderTarget(void *target) = 0;
    /** 停止解码并移除图层；返回后不再调用 requestKeyframe。 */
    virtual void stop() = 0;
};

/**
 * 创建解码渲染器。requestKeyframe 在需要关键帧时调用（起播、解码失败），由传输层发 PLI；
 * counters 由调用方持有，生命周期长于渲染器。
 */
int startVideoRenderer(void *renderTarget, std::function<void()> requestKeyframe,
                       std::shared_ptr<ReceiverCounters> counters, std::unique_ptr<VideoRenderer> &out);

}  // namespace gorc::video
