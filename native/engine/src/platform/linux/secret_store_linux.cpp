// Linux 安全存储（docs/03 §4.1、ADR-036）：经 libsecret 存进系统钥匙环（GNOME 为“登录”钥匙环，由登录密码保护）。
// 钥匙环锁着时系统会弹窗要密码（自动登录的电脑每次开机第一次用时都会）；没有钥匙环服务时如实报告不可用，不退回明文文件。
#include <libsecret/secret.h>

#include <string>

#include "gorc/engine.h"
#include "platform/linux/portal_session.hpp"
#include "platform/secret_store.hpp"
#include "util/log.hpp"

namespace gorc::platform::secret {
namespace {

constexpr const char *kTag = "secret";

const SecretSchema *schema() {
    static const SecretSchema value = [] {
        SecretSchema created{};
        created.name = "com.go.rc.secret";
        created.flags = SECRET_SCHEMA_NONE;
        created.attributes[0] = {"name", SECRET_SCHEMA_ATTRIBUTE_STRING};
        return created;
    }();
    return &value;
}

/** 有错误时记下并返回 GORC_ERR_UNAVAILABLE；消息来自系统服务，不含条目内容。 */
int check(GError *&error, const char *operation) {
    if (error == nullptr) return GORC_OK;
    log::warn(kTag, std::string("钥匙环不可用：") + operation + "，" + error->message);
    g_clear_error(&error);
    return GORC_ERR_UNAVAILABLE;
}

}  // namespace

// 钥匙环不需要目录；共享屏幕的授权凭据存成这个目录下的文件（portal_session.cpp）。
int setDirectory(const std::string &directory) {
    linux_desktop::PortalSession::instance().setDirectory(directory);
    return GORC_OK;
}

int put(const std::string &name, const uint8_t *value, size_t length) {
    GError *error = nullptr;
    SecretValue *secret = secret_value_new(reinterpret_cast<const gchar *>(value), static_cast<gssize>(length), "application/octet-stream");
    const std::string label = "GoRC " + name;
    secret_password_store_binary_sync(schema(), SECRET_COLLECTION_DEFAULT, label.c_str(), secret, nullptr, &error, "name", name.c_str(),
                                      nullptr);
    secret_value_unref(secret);
    return check(error, "写入");
}

int get(const std::string &name, std::vector<uint8_t> &out) {
    GError *error = nullptr;
    SecretValue *secret = secret_password_lookup_binary_sync(schema(), nullptr, &error, "name", name.c_str(), nullptr);
    if (error != nullptr) return check(error, "读取");
    if (secret == nullptr) return GORC_ERR_NOT_FOUND;
    gsize length = 0;
    const gchar *data = secret_value_get(secret, &length);
    out.assign(data, data + length);
    secret_value_unref(secret);
    return GORC_OK;
}

int remove(const std::string &name) {
    GError *error = nullptr;
    secret_password_clear_sync(schema(), nullptr, &error, "name", name.c_str(), nullptr);
    return check(error, "删除");
}

}  // namespace gorc::platform::secret
