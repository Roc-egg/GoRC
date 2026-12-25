// 引擎里由 Swift 直接调用的接口（native/engine/include/gorc/engine.h），主应用与广播扩展共用；实现随静态的 Shared.framework
// 链接进来。画面按帧送入，不能绕经 Kotlin（ADR-003）。
#pragma once

#define GORC_SCREEN_FEED_IDLE 1
#define GORC_SCREEN_FEED_ACTIVE 2

int gorc_screen_feed_set_state(int state);
int gorc_screen_frame_submit(void *pixel_buffer, int orientation);
