// 鸿蒙的声音播放（ADR-045）：OHAudio 的渲染器，低时延模式，按声卡的节奏来要数据；换输出设备由系统跟过去。
#include <ohaudio/native_audiorenderer.h>
#include <ohaudio/native_audiostreambuilder.h>

#include <string>
#include <utility>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "util/log.hpp"

namespace gorc::audio {
namespace {

constexpr const char *kTag = "audio";

class OhosSink final : public AudioSink {
public:
    explicit OhosSink(RenderCallback render) : render_(std::move(render)) {}

    ~OhosSink() override {
        if (renderer_ == nullptr) return;
        OH_AudioRenderer_Stop(renderer_);
        OH_AudioRenderer_Release(renderer_);  // 返回后不再有回调
    }

    int start() {
        OH_AudioStreamBuilder *builder = nullptr;
        if (OH_AudioStreamBuilder_Create(&builder, AUDIOSTREAM_TYPE_RENDERER) != AUDIOSTREAM_SUCCESS) return GORC_ERR_INTERNAL;
        OH_AudioStreamBuilder_SetSamplingRate(builder, kSampleRate);
        OH_AudioStreamBuilder_SetChannelCount(builder, kChannels);
        OH_AudioStreamBuilder_SetSampleFormat(builder, AUDIOSTREAM_SAMPLE_F32LE);
        OH_AudioStreamBuilder_SetLatencyMode(builder, AUDIOSTREAM_LATENCY_MODE_FAST);
        OH_AudioStreamBuilder_SetRendererInfo(builder, AUDIOSTREAM_USAGE_MOVIE);
        OH_AudioStreamBuilder_SetRendererWriteDataCallback(builder, &OhosSink::onWrite, this);
        OH_AudioStream_Result result = OH_AudioStreamBuilder_GenerateRenderer(builder, &renderer_);
        OH_AudioStreamBuilder_Destroy(builder);
        if (result == AUDIOSTREAM_SUCCESS) result = OH_AudioRenderer_Start(renderer_);
        if (result == AUDIOSTREAM_SUCCESS) return GORC_OK;
        log::warn(kTag, "打不开声音输出（" + std::to_string(result) + "）");
        return GORC_ERR_UNAVAILABLE;
    }

private:
    static OH_AudioData_Callback_Result onWrite(OH_AudioRenderer *, void *self, void *data, int32_t size) {
        const auto frames = static_cast<size_t>(size) / (kChannels * sizeof(float));
        static_cast<OhosSink *>(self)->render_(static_cast<float *>(data), frames);
        return AUDIO_DATA_CALLBACK_RESULT_VALID;
    }

    const RenderCallback render_;
    OH_AudioRenderer *renderer_ = nullptr;
};

}  // namespace

int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out) {
    auto sink = std::make_unique<OhosSink>(std::move(render));
    const int result = sink->start();
    if (result == GORC_OK) out = std::move(sink);
    return result;
}

}  // namespace gorc::audio
