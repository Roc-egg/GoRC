// 自动解锁的平台接口（engine.h 的 gorc_session_*；docs/03 §8、ADR-035）。只有 macOS 能由普通应用完成：锁屏时照样能注入按键。
// Windows 的锁屏在受保护的桌面上，要先有系统服务（docs/01 §7.6 无人值守）。
#pragma once

#include <string>

namespace gorc::session {

bool unlockSupported();

/** 1 锁着，0 没锁。 */
int isLocked();

/** 点亮屏幕，等到显示器可用；已经亮着时立即返回。macOS 的屏幕采集也用它：显示器熄灭着就采集不到画面。 */
int wake();

/** 登录密码对不对：GORC_OK 或 GORC_ERR_AUTH_FAILED。只问系统，不影响当前会话。 */
int checkPassword(const std::string &password);

/** 锁着时输入密码解锁；没有锁时什么也不做。密码不对返回 GORC_ERR_AUTH_FAILED，不重试。 */
int unlock(const std::string &password);

}  // namespace gorc::session
