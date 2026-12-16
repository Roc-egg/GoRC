// 平台安全存储的内部接口（engine.h：gorc_secret_*）。参数已由 api/secret.cpp 校验。
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace gorc::platform::secret {

/** 只有 Windows 需要目录；其他平台忽略。 */
int setDirectory(const std::string &directory);

int put(const std::string &name, const uint8_t *value, size_t length);

/** 成功时写入 out；不存在返回 GORC_ERR_NOT_FOUND。 */
int get(const std::string &name, std::vector<uint8_t> &out);

/** 不存在也返回 GORC_OK。 */
int remove(const std::string &name);

}  // namespace gorc::platform::secret
