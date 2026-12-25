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

/** 有的钥匙环（KWallet）锁着时连有没有这一条都不说。 */
bool defaultCollectionLocked() {
    SecretService *service = secret_service_get_sync(SECRET_SERVICE_NONE, nullptr, nullptr);
    if (service == nullptr) return false;
    SecretCollection *collection =
        secret_collection_for_alias_sync(service, SECRET_COLLECTION_DEFAULT, SECRET_COLLECTION_NONE, nullptr, nullptr);
    g_object_unref(service);
    if (collection == nullptr) return false;
    const bool locked = secret_collection_get_locked(collection) != FALSE;
    g_object_unref(collection);
    return locked;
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
    GHashTable *attributes = secret_attributes_build(schema(), "name", name.c_str(), nullptr);
    // 不用 secret_password_lookup：钥匙环锁着、用户取消了解锁时它报告“没有这一条”。上层会当成第一次运行，
    // 重新生成设备身份并覆盖原来的，对方信任过的设备就不再认得本机。自动登录的电脑每次开机都会遇到。
    const auto flags = static_cast<SecretSearchFlags>(SECRET_SEARCH_ALL | SECRET_SEARCH_UNLOCK | SECRET_SEARCH_LOAD_SECRETS);
    GList *items = secret_service_search_sync(nullptr, schema(), attributes, flags, nullptr, &error);
    g_hash_table_unref(attributes);
    if (error != nullptr) return check(error, "读取");
    const bool exists = items != nullptr;
    bool found = false;
    for (GList *at = items; at != nullptr && !found; at = at->next) {
        SecretValue *secret = secret_item_get_secret(SECRET_ITEM(at->data));
        if (secret == nullptr) continue;
        gsize length = 0;
        const gchar *data = secret_value_get(secret, &length);
        out.assign(data, data + length);
        secret_value_unref(secret);
        found = true;
    }
    g_list_free_full(items, g_object_unref);
    if (found) return GORC_OK;
    if (exists || defaultCollectionLocked()) {
        log::warn(kTag, "钥匙环还锁着，读不到保存的内容");
        return GORC_ERR_UNAVAILABLE;
    }
    return GORC_ERR_NOT_FOUND;
}

int remove(const std::string &name) {
    GError *error = nullptr;
    secret_password_clear_sync(schema(), nullptr, &error, "name", name.c_str(), nullptr);
    return check(error, "删除");
}

}  // namespace gorc::platform::secret
