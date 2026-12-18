// 没有光标读取实现的平台（移动端、Linux 等不能被控的平台，ADR-021）：gorc_cursor_get_state 返回 GORC_ERR_NOT_SUPPORTED。
#include "cursor/cursor.hpp"

namespace gorc::cursor {

int cursorState(int64_t, gorc_cursor_state &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::cursor
