// 视频发送与接收的平台无关接口（docs/02 §4.1 的 video/send、video/recv）。
//
// 传输层（transport/peer.cpp）只认识“编码好的 Annex-B 帧”：发送端由平台实现采集与硬件编码后交上来，
// 接收端把组好的帧交给平台实现解码与渲染。各平台实现放在 platform/<平台>/，没有实现的平台由
// platform/video_source_unsupported.cpp 与 video_renderer_unsupported.cpp 返回 GORC_ERR_NOT_SUPPORTED。
#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <functional>
#include <limits>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "util/clock.hpp"

namespace gorc::video {

/** 编码或解码由谁完成；数值与 engine.h 的 GORC_CODEC_* 相同。 */
enum class CodecKind { Unknown = 0, Hardware = 1, Software = 2 };

/** 正在用的编码器或解码器，只供统计显示：一眼看出有没有用上显卡。 */
struct CodecInfo {
    CodecKind kind = CodecKind::Unknown;
    std::string name;  // 系统或驱动报告的名称，可能为空
};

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
    CodecInfo encoder;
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

/** 结束本次会话的屏幕共享（engine.h 的 gorc_screen_capture_stop）；只有鸿蒙与 Linux 实现，见 api/peer.cpp。 */
int stopScreenCapture();

/** iOS 宿主送来的画面（engine.h 的 gorc_screen_feed_set_state、gorc_screen_frame_submit）；只有 iOS 实现。 */
int setScreenFeedState(int state);
int submitScreenFrame(void *pixelBuffer, int orientation);

/** 帧没有采集时间戳（对端没有协商 abs-capture-time）。 */
constexpr int64_t kNoCaptureTime = std::numeric_limits<int64_t>::min();

/**
 * 最近一段时间每帧的“呈现时刻（本机引擎时钟）− 采集时刻（被控端引擎时钟）”（docs/04 §11）。
 * 两端时钟不同源，这个差值加上时钟偏差（clock-ping 求出，由调用方处理）才是端到端延迟；分位数随之平移，所以只存差值。
 */
class LatencyWindow {
public:
    /** 渲染器在帧解码并交给显示之后调用。 */
    void record(int64_t captureMicros) {
        if (captureMicros == kNoCaptureTime) return;
        const int64_t now = clock::nowMicros();
        std::lock_guard<std::mutex> lock(mutex_);
        samples_.push_back({now, now - captureMicros});
        while (!samples_.empty() && (samples_.size() > kMaxSamples || now - samples_.front().at > kWindowMicros)) {
            samples_.pop_front();
        }
    }

    /** 最近 2 秒的样本数与中位数、P95（微秒）；没有样本时 count 为 0。 */
    void percentiles(int &count, int64_t &p50, int64_t &p95) {
        std::vector<int64_t> values;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const int64_t now = clock::nowMicros();
            for (const Sample &sample : samples_) {
                if (now - sample.at <= kWindowMicros) values.push_back(sample.raw);
            }
        }
        count = static_cast<int>(values.size());
        p50 = 0;
        p95 = 0;
        if (values.empty()) return;
        std::sort(values.begin(), values.end());
        p50 = values[(values.size() - 1) / 2];
        p95 = values[(values.size() - 1) * 95 / 100];
    }

private:
    struct Sample {
        int64_t at;
        int64_t raw;
    };
    static constexpr int64_t kWindowMicros = 2000000;
    static constexpr size_t kMaxSamples = 512;
    std::mutex mutex_;
    std::deque<Sample> samples_;
};

/** 接收端统计；解码器在自己的线程上更新，gorc_video_get_stats 随时读取。 */
struct ReceiverCounters {
    std::atomic<uint64_t> framesReceived{0};
    std::atomic<uint64_t> framesDecoded{0};
    std::atomic<uint64_t> framesDropped{0};
    std::atomic<uint64_t> bytesReceived{0};
    std::atomic<int> width{0};
    std::atomic<int> height{0};
    LatencyWindow latency;

    /** 解码器建好（或中途换了一个）之后调用，可以在任意线程。 */
    void setDecoder(CodecInfo info) {
        std::lock_guard<std::mutex> lock(decoderMutex_);
        decoder_ = std::move(info);
    }
    CodecInfo decoder() {
        std::lock_guard<std::mutex> lock(decoderMutex_);
        return decoder_;
    }

private:
    std::mutex decoderMutex_;
    CodecInfo decoder_;
};

/** 一个正在运行的“解码 + 渲染”器。 */
class VideoRenderer {
public:
    virtual ~VideoRenderer() = default;
    /**
     * 送入组好的一帧（Annex-B）；在网络线程上调用，实现方只入队、不解码。captureMicros 为被控端引擎时钟的采集时刻
     * （没有时为 kNoCaptureTime）：这一帧解码并交给显示后，实现方以它调用 counters 的 latency.record。
     */
    virtual void submit(std::vector<std::byte> &&frame, int64_t captureMicros) = 0;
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
