// 手机上由系统决定应用能不能在后台运行，没有这一项（ADR-046）。
#include "gorc/engine.h"
#include "power/keep_awake.hpp"

namespace gorc::power {

int setKeepAwake(bool) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::power
