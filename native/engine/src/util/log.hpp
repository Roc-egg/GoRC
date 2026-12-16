// 引擎内部日志：经 gorc_set_log_callback 交给 Kotlin 的 core:log，不直接写文件或控制台。
#pragma once

#include <string>

#include "gorc/engine.h"

namespace gorc::log {

/** 与 engine.h 的 GORC_LOG_* 一致。 */
enum class Level : int { Debug = 0, Info = 1, Warn = 2, Error = 3 };

/** 当前是否会输出该级别；拼接消息前先判断，避免热路径上的无用字符串构造。 */
bool enabled(Level level);

/** 输出一条日志；message 中的 IP 地址会先打码。 */
void write(Level level, const char *tag, const std::string &message);

/**
 * 把文本中的 IPv4 / IPv6 地址打码（docs/05 §6）：IPv4 保留前两段（192.168.x.x），IPv6 只保留前两组。
 * libdatachannel 的日志里会出现候选地址，必须在离开引擎前处理。
 */
std::string redactAddresses(const std::string &text);

/** 替换日志回调（gorc_set_log_callback 的实现）。回调执行期间持锁，回调里不得再调用本函数。 */
void setSink(gorc_log_callback callback, void *user, int minLevel);

inline void debug(const char *tag, const std::string &message) { write(Level::Debug, tag, message); }
inline void info(const char *tag, const std::string &message) { write(Level::Info, tag, message); }
inline void warn(const char *tag, const std::string &message) { write(Level::Warn, tag, message); }
inline void error(const char *tag, const std::string &message) { write(Level::Error, tag, message); }

}  // namespace gorc::log
