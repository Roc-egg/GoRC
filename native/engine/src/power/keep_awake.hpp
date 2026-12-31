// 不让电脑自己睡眠（engine.h 的 gorc_keep_awake_set，ADR-046）。各平台只实现“要不要”，是否接着电源也由平台查。
#pragma once

namespace gorc::power {

/** 按 wanted 与现在是否接着电源，占住或放开；重复调用没有副作用。返回 GORC_OK 或 GORC_ERR_*。 */
int setKeepAwake(bool wanted);

}  // namespace gorc::power
