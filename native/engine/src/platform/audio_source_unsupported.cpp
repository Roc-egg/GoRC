// 系统不让应用采集别的应用播放的声音（iOS、鸿蒙，ADR-045）。
#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"

namespace gorc::audio {

bool captureSupported() { return false; }

int startCapture(CaptureCallback, std::unique_ptr<AudioSource> &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::audio
