// Linux 的声音（ADR-045）：经 GStreamer 的 PulseAudio 元件，PipeWire 的系统上由它的兼容层接手。
// 采集录默认输出的“监听源”，就是正在播放的全部声音；换了输出设备由声音服务自己跟过去。
#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/gst.h>

#include <cstring>
#include <string>
#include <utility>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "platform/linux/gst_common.hpp"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::audio {
namespace {

constexpr const char *kTag = "audio";
constexpr const char *kFormat = "audio/x-raw,format=F32LE,rate=48000,channels=2,layout=interleaved";
constexpr GstClockTime kStartTimeout = 3 * GST_SECOND;
constexpr size_t kFrameBytes = kFrameSamples * kChannels * sizeof(float);

struct UnrefObject {
    void operator()(GstElement *element) const { gst_object_unref(element); }
};
/** 从管线里借出来的元件。 */
using Element = std::unique_ptr<GstElement, UnrefObject>;

gst::Pipeline build(const std::string &description) {
    GError *error = nullptr;
    gst::Pipeline pipeline(gst_parse_launch(description.c_str(), &error));
    if (error != nullptr) {
        log::warn(kTag, std::string("建不起声音管线：") + error->message);
        g_error_free(error);
        return nullptr;
    }
    return pipeline;
}

/** 开始运行并等到有结果：连不上声音服务时在这里就知道。 */
bool run(GstElement *pipeline) {
    if (gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE &&
        gst_element_get_state(pipeline, nullptr, nullptr, kStartTimeout) != GST_STATE_CHANGE_FAILURE) {
        return true;
    }
    const gst::Bus bus(gst_element_get_bus(pipeline));
    log::warn(kTag, "声音设备打不开：" + gst::takeError(bus.get()));
    return false;
}

class LinuxSource final : public AudioSource {
public:
    explicit LinuxSource(CaptureCallback onAudio) : onAudio_(std::move(onAudio)) {}

    int start() {
        pipeline_ = build(std::string("pulsesrc device=@DEFAULT_MONITOR@ client-name=GoRC buffer-time=60000 latency-time=10000 ! "
                                      "audioconvert ! audioresample ! ") +
                          kFormat + " ! appsink name=out sync=false max-buffers=50 drop=true");
        if (!pipeline_) return GORC_ERR_UNAVAILABLE;
        const Element sink(gst_bin_get_by_name(GST_BIN(pipeline_.get()), "out"));
        GstAppSinkCallbacks callbacks{};
        callbacks.new_sample = &LinuxSource::onSample;
        gst_app_sink_set_callbacks(GST_APP_SINK(sink.get()), &callbacks, this, nullptr);
        return run(pipeline_.get()) ? GORC_OK : GORC_ERR_UNAVAILABLE;
    }

private:
    static GstFlowReturn onSample(GstAppSink *sink, gpointer self) {
        const gst::Sample sample(gst_app_sink_pull_sample(sink));
        if (!sample) return GST_FLOW_EOS;
        GstBuffer *buffer = gst_sample_get_buffer(sample.get());
        GstMapInfo map;
        if (buffer == nullptr || !gst_buffer_map(buffer, &map, GST_MAP_READ)) return GST_FLOW_OK;
        const size_t frames = map.size / (kChannels * sizeof(float));
        const int64_t captured = clock::nowMicros() - static_cast<int64_t>(frames) * 1'000'000 / kSampleRate;
        static_cast<LinuxSource *>(self)->onAudio_(reinterpret_cast<const float *>(map.data), frames, captured);
        gst_buffer_unmap(buffer, &map);
        return GST_FLOW_OK;
    }

    const CaptureCallback onAudio_;
    gst::Pipeline pipeline_;  // 释放时先停到 NULL，之后不再有回调
};

class LinuxSink final : public AudioSink {
public:
    explicit LinuxSink(RenderCallback render) : render_(std::move(render)) {}

    int start() {
        // 队列里最多两帧：声卡放掉多少就来要多少。
        pipeline_ = build("appsrc name=in format=time block=false max-bytes=" + std::to_string(2 * kFrameBytes) + " caps=" + kFormat +
                          " ! audioconvert ! audioresample ! pulsesink client-name=GoRC buffer-time=40000 latency-time=10000");
        if (!pipeline_) return GORC_ERR_UNAVAILABLE;
        const Element source(gst_bin_get_by_name(GST_BIN(pipeline_.get()), "in"));
        GstAppSrcCallbacks callbacks{};
        callbacks.need_data = &LinuxSink::onNeedData;
        gst_app_src_set_callbacks(GST_APP_SRC(source.get()), &callbacks, this, nullptr);
        return run(pipeline_.get()) ? GORC_OK : GORC_ERR_UNAVAILABLE;
    }

private:
    static void onNeedData(GstAppSrc *source, guint, gpointer self) {
        auto *sink = static_cast<LinuxSink *>(self);
        GstBuffer *buffer = gst_buffer_new_allocate(nullptr, kFrameBytes, nullptr);
        GstMapInfo map;
        if (!gst_buffer_map(buffer, &map, GST_MAP_WRITE)) {
            gst_buffer_unref(buffer);
            return;
        }
        sink->render_(reinterpret_cast<float *>(map.data), kFrameSamples);
        gst_buffer_unmap(buffer, &map);
        GST_BUFFER_PTS(buffer) = gst_util_uint64_scale(sink->frames_, GST_SECOND, 100);
        GST_BUFFER_DURATION(buffer) = GST_SECOND / 100;
        ++sink->frames_;
        gst_app_src_push_buffer(source, buffer);  // 接管 buffer
    }

    const RenderCallback render_;
    guint64 frames_ = 0;
    gst::Pipeline pipeline_;
};

}  // namespace

bool captureSupported() { return gst::ready() && gst::available("pulsesrc"); }

int startCapture(CaptureCallback onAudio, std::unique_ptr<AudioSource> &out) {
    if (!captureSupported()) return GORC_ERR_NOT_SUPPORTED;
    auto source = std::make_unique<LinuxSource>(std::move(onAudio));
    const int result = source->start();
    if (result == GORC_OK) out = std::move(source);
    return result;
}

int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out) {
    if (!gst::ready() || !gst::available("pulsesink")) return GORC_ERR_UNAVAILABLE;
    auto sink = std::make_unique<LinuxSink>(std::move(render));
    const int result = sink->start();
    if (result == GORC_OK) out = std::move(sink);
    return result;
}

}  // namespace gorc::audio
