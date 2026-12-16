#pragma once

namespace gorc::transport {

/** gorc_diag_datachannel_loopback 的实现；返回 GORC_OK 或 GORC_ERR_*。 */
int datachannelLoopback(int timeoutMs, int *elapsedMs);

}  // namespace gorc::transport
