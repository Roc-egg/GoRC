// 系统剪贴板变过多少次（engine.h 的 gorc_clipboard_change_count，ADR-043）：上层据此决定要不要读内容，读写都由 AWT 完成。
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace gorc::clipboard {

/** 说不出来（没有图形会话）时返回 false。数值只用来比较是否相同。 */
bool changeCount(int64_t &out);

/** 把这些文件放进剪贴板：GORC_OK、GORC_ERR_NOT_SUPPORTED（由上层用 AWT 写）或 GORC_ERR_INTERNAL。 */
int setFiles(const std::vector<std::string> &paths);

}  // namespace gorc::clipboard
