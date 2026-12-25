#include "platform/linux/h264_encoder_gst.hpp"

#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/video/video.h>

#include <algorithm>
#include <cstring>
#include <iterator>
#include <mutex>
#include <thread>
#include <vector>

#include "util/clock.hpp"
#include "util/log.hpp"
#include "video/annexb.hpp"

namespace gorc::gst {
namespace {

constexpr const char *kTag = "video";
/** 送进第一帧后这么久还没有输出，当作这个编码器不能用。 */
constexpr double kFirstOutputSeconds = 2.0;

struct Candidate {
    const char *element;
    /** 编码器接受的系统内存格式。 */
    const char *input;
    /** 码率属性的单位换算：kbps × scale。 */
    int bitrateScale;
    void (*configure)(GstElement *, const EncoderFormat &);
};

// 共同的要求（docs/04 §5）：恒定码率、没有 B 帧（B 帧要等后一帧，延迟多一帧以上）、只在需要时出关键帧。
void configureVa(GstElement *encoder, const EncoderFormat &) {
    set(encoder, "rate-control", "cbr");
    set(encoder, "b-frames", 0);
    set(encoder, "ref-frames", 1);
    set(encoder, "key-int-max", 1024);  // 上限
    set(encoder, "target-usage", 6);    // 偏速度
}

void configureVaapi(GstElement *encoder, const EncoderFormat &) {
    set(encoder, "rate-control", "cbr");
    set(encoder, "max-bframes", 0);
    set(encoder, "keyframe-period", 100000);
    set(encoder, "quality-level", 6);
}

void configureNvenc(GstElement *encoder, const EncoderFormat &) {
    set(encoder, "preset", "low-latency-hq");
    set(encoder, "rc-mode", "cbr");
    set(encoder, "bframes", 0);
    set(encoder, "gop-size", -1);
    set(encoder, "zerolatency", "true");
}

void configureX264(GstElement *encoder, const EncoderFormat &format) {
    set(encoder, "tune", "zerolatency");
    // 1080p60 以上用最快的一档：再慢就赶不上帧率，排队变成延迟。
    const double pixelRate = static_cast<double>(format.width) * format.height * format.fps;
    set(encoder, "speed-preset", pixelRate > 1920.0 * 1080 * 60 ? "ultrafast" : "superfast");
    set(encoder, "key-int-max", G_MAXINT);
    set(encoder, "bframes", 0);
    set(encoder, "aud", "false");
    set(encoder, "vbv-buf-capacity", 200);
    // 换场不插关键帧：突然多出几十万字节会把网络塞住。
    set(encoder, "option-string", "scenecut=0");
}

void configureOpenH264(GstElement *encoder, const EncoderFormat &) {
    set(encoder, "usage-type", "screen");
    set(encoder, "rate-control", "bitrate");
    set(encoder, "complexity", "low");
    set(encoder, "gop-size", G_MAXINT);
    set(encoder, "scene-change-detection", "false");
    set(encoder, "background-detection", "false");
    set(encoder, "enable-frame-skip", "false");
    set(encoder, "multi-thread", 0);
}

const Candidate kCandidates[] = {
    {"vah264enc", "NV12", 1, configureVa},          {"vah264lpenc", "NV12", 1, configureVa},
    {"vaapih264enc", "NV12", 1, configureVaapi},    {"nvh264enc", "NV12", 1, configureNvenc},
    {"x264enc", "I420", 1, configureX264},          {"openh264enc", "I420", 1000, configureOpenH264},
};

/** 上次成功的那个，以及试过不能用的：改画质时重建编码器不用从头再试一遍。 */
std::mutex choiceMutex;
size_t preferred = 0;                                  // choiceMutex 保护
bool unusable[std::size(kCandidates)] = {};            // choiceMutex 保护

void markUnusable(size_t index) {
    std::lock_guard<std::mutex> lock(choiceMutex);
    // 软件编码器也失败时不排除：没有别的可用，下次换个尺寸也许就行。
    if (std::strcmp(kCandidates[index].element, "x264enc") != 0) unusable[index] = true;
    preferred = 0;
}

double nowSeconds() { return static_cast<double>(clock::nowMicros()) / 1e6; }

}  // namespace

std::unique_ptr<H264EncoderGst> H264EncoderGst::create(const EncoderFormat &format, video::EncodedFrameSink sink) {
    if (!ready()) return nullptr;
    std::vector<size_t> order;
    {
        std::lock_guard<std::mutex> lock(choiceMutex);
        if (!unusable[preferred]) order.push_back(preferred);
        for (size_t i = 0; i < std::size(kCandidates); ++i) {
            if (i != preferred && !unusable[i]) order.push_back(i);
        }
    }
    std::unique_ptr<H264EncoderGst> encoder(new H264EncoderGst(format, std::move(sink)));
    for (const size_t index : order) {
        if (!available(kCandidates[index].element)) continue;
        if (encoder->start(index)) {
            std::lock_guard<std::mutex> lock(choiceMutex);
            preferred = index;
            return encoder;
        }
        markUnusable(index);
    }
    log::warn(kTag, "没有能用的 H.264 编码器：请安装 gstreamer1.0-plugins-ugly");
    return nullptr;
}

H264EncoderGst::H264EncoderGst(const EncoderFormat &format, video::EncodedFrameSink sink)
    : format_(format), sink_(std::move(sink)) {}

H264EncoderGst::~H264EncoderGst() {
    // 先停管线（同步等流线程退出），之后不会再调用 sink_。
    pipeline_.reset();
}

bool H264EncoderGst::start(size_t index) {
    const Candidate &candidate = kCandidates[index];
    const int threads = static_cast<int>(std::clamp(std::thread::hardware_concurrency() / 2, 1u, 4u));
    const std::string size = "width=" + std::to_string(format_.width) + ",height=" + std::to_string(format_.height);
    const std::string rate = "framerate=" + std::to_string(format_.fps) + "/1";
    // 先缩后转：缩小时要转换的像素少得多。色彩固定为 BT.709 limited，与其他平台一致。
    const std::string description =
        "appsrc name=source is-live=true format=time block=false max-buffers=2 leaky-type=downstream caps=video/x-raw,format=" +
        std::string(format_.pixelFormat) + ",width=" + std::to_string(format_.sourceWidth) +
        ",height=" + std::to_string(format_.sourceHeight) + "," + rate + ",colorimetry=" +
        (std::strcmp(format_.pixelFormat, "I420") == 0 ? "bt709" : "sRGB") +
        " ! videoscale method=bilinear add-borders=false n-threads=" + std::to_string(threads) +
        " ! videoconvert n-threads=" + std::to_string(threads) + " ! video/x-raw,format=" + candidate.input + "," + size + "," +
        rate + ",colorimetry=bt709,pixel-aspect-ratio=1/1 ! " + candidate.element +
        " name=encoder ! h264parse config-interval=-1 ! video/x-h264,stream-format=byte-stream,alignment=au"
        " ! appsink name=output sync=false async=false max-buffers=0 emit-signals=true";
    GError *error = nullptr;
    Pipeline pipeline(gst_parse_launch(description.c_str(), &error));
    if (!pipeline || error != nullptr) {
        log::info(kTag, std::string(candidate.element) + " 不能用：" + (error != nullptr ? error->message : "建不起管线"));
        g_clear_error(&error);
        return false;
    }
    const auto borrow = [&](const char *name) {
        GstElement *element = gst_bin_get_by_name(GST_BIN(pipeline.get()), name);
        if (element != nullptr) gst_object_unref(element);  // 管线持有它，这里只借用
        return element;
    };
    source_ = borrow("source");
    encoder_ = borrow("encoder");
    output_ = borrow("output");
    candidate.configure(encoder_, format_);
    set(encoder_, "bitrate", format_.bitrateKbps * candidate.bitrateScale);
    g_signal_connect(output_, "new-sample", G_CALLBACK(onSample), this);
    bus_.reset(gst_element_get_bus(pipeline.get()));
    if (gst_element_set_state(pipeline.get(), GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
        log::info(kTag, std::string(candidate.element) + " 启动失败：" + takeError(bus_.get()));
        return false;
    }
    pipeline_ = std::move(pipeline);
    candidate_ = index;
    name_ = candidate.element;
    submitted_ = 0;
    delivered_ = 0;
    log::info(kTag, "H.264 编码器已创建（" + name_ + "，" + std::to_string(format_.width) + "×" + std::to_string(format_.height) +
                        "，" + std::to_string(format_.fps) + " fps，" + std::to_string(format_.bitrateKbps) + " kbps）");
    return true;
}

bool H264EncoderGst::encode(GstBuffer *buffer, double timestampSeconds, bool keyframe) {
    if (keyframe && submitted_.load() > 0) {
        gst_element_send_event(output_, gst_video_event_new_upstream_force_key_unit(GST_CLOCK_TIME_NONE, TRUE, ++keyframes_));
    }
    GST_BUFFER_PTS(buffer) = static_cast<GstClockTime>(timestampSeconds * GST_SECOND);
    GST_BUFFER_DTS(buffer) = GST_CLOCK_TIME_NONE;
    GST_BUFFER_DURATION(buffer) = GST_SECOND / static_cast<guint64>(std::max(1, format_.fps));
    if (submitted_.fetch_add(1) == 0) startedAt_ = nowSeconds();
    return gst_app_src_push_buffer(GST_APP_SRC(source_), buffer) == GST_FLOW_OK;
}

bool H264EncoderGst::setBitrate(int kbps) {
    if (!mutableWhilePlaying(encoder_, "bitrate")) return false;
    set(encoder_, "bitrate", kbps * kCandidates[candidate_].bitrateScale);
    format_.bitrateKbps = kbps;
    return true;
}

bool H264EncoderGst::failed() {
    std::string reason = takeError(bus_.get());
    if (reason.empty() && delivered_.load() == 0 && submitted_.load() > 0 && nowSeconds() - startedAt_ > kFirstOutputSeconds) {
        reason = "没有输出";
    }
    if (reason.empty()) return false;
    log::warn(kTag, "编码器 " + name_ + " 出错，换下一个：" + reason);
    markUnusable(candidate_);
    return true;
}

GstFlowReturn H264EncoderGst::onSample(GstElement *sink, gpointer self) {
    const Sample sample(gst_app_sink_pull_sample(GST_APP_SINK(sink)));
    if (sample) static_cast<H264EncoderGst *>(self)->deliver(sample.get());
    return GST_FLOW_OK;
}

void H264EncoderGst::deliver(GstSample *sample) {
    GstBuffer *buffer = gst_sample_get_buffer(sample);
    GstMapInfo map;
    if (buffer == nullptr || !gst_buffer_map(buffer, &map, GST_MAP_READ)) return;
    // 只留参数集与画面：h264parse 会在每帧前加访问单元分隔符，x264 在关键帧里放几百字节的版本说明。
    // 发送端按“关键帧以 SPS 开头”认关键帧（video_send_handler），前面多出任何东西，带宽骤降后就再也等不到它。
    std::vector<std::byte> frame;
    frame.reserve(map.size + 16);
    bool keyframe = false;
    for (const video::NalUnit &nal : video::splitAnnexB(map.data, map.size)) {
        const uint8_t type = nal.type();
        if (type != video::kNalSps && type != video::kNalPps && type != video::kNalSlice && type != video::kNalIdr) continue;
        if (type == video::kNalIdr) keyframe = true;
        for (const uint8_t byte : {0, 0, 0, 1}) frame.push_back(static_cast<std::byte>(byte));
        const auto *data = reinterpret_cast<const std::byte *>(nal.data);
        frame.insert(frame.end(), data, data + nal.size);
    }
    gst_buffer_unmap(buffer, &map);
    delivered_.fetch_add(1);
    if (frame.empty()) return;
    // x264enc 把时间戳整体后移 1000 小时（避免 DTS 为负）并相应改了 segment，换算成运行时间才是送进去的值。
    const GstClockTime running =
        gst_segment_to_running_time(gst_sample_get_segment(sample), GST_FORMAT_TIME, GST_BUFFER_PTS(buffer));
    const double timestamp = GST_CLOCK_TIME_IS_VALID(running) ? static_cast<double>(running) / GST_SECOND : nowSeconds();
    sink_(std::move(frame), timestamp, keyframe);
}

}  // namespace gorc::gst
