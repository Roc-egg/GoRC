// libdatachannel 日志接入引擎日志（tag "rtc"），避免它默认往标准输出打印带 IP 的日志。
#pragma once

namespace gorc::transport {

/** 按当前引擎日志级别重新配置 libdatachannel 日志；任何使用 libdatachannel 的入口在首次使用前调用。 */
void configureRtcLogging(int minLevel, bool hasSink);

/** 首次使用 libdatachannel 前确保日志已接管；之后的级别变化由 gorc_set_log_callback 负责。 */
void ensureRtcLogging();

/** 任何使用 libdatachannel 的入口先调用：接管日志、处理 SIGPIPE（util/signals.hpp）。 */
void prepareTransport();

}  // namespace gorc::transport
