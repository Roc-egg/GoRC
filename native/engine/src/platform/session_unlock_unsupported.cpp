// 不能由普通应用解锁的平台（ADR-035）。
#include "gorc/engine.h"
#include "session/session_unlock.hpp"

namespace gorc::session {

bool unlockSupported() { return false; }
int isLocked() { return GORC_ERR_NOT_SUPPORTED; }
int wake() { return GORC_ERR_NOT_SUPPORTED; }
int checkPassword(const std::string &) { return GORC_ERR_NOT_SUPPORTED; }
int unlock(const std::string &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::session
