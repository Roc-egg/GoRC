// Android、iOS、Linux：安全存储由 Kotlin 直接调用平台接口（core:storage），引擎不提供。
#include "gorc/engine.h"
#include "platform/secret_store.hpp"

namespace gorc::platform::secret {

int setDirectory(const std::string &) { return GORC_OK; }

int put(const std::string &, const uint8_t *, size_t) { return GORC_ERR_NOT_SUPPORTED; }

int get(const std::string &, std::vector<uint8_t> &) { return GORC_ERR_NOT_SUPPORTED; }

int remove(const std::string &) { return GORC_ERR_NOT_SUPPORTED; }

}  // namespace gorc::platform::secret
