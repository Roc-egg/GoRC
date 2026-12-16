// 鸿蒙安全存储：Asset Store Kit（关键资产存储），别名为条目名，设备首次解锁后可访问。
// 资产由系统按应用隔离并加密保存，卸载应用即删除，不随备份迁移。
#include <asset/asset_api.h>

#include <string>

#include "gorc/engine.h"
#include "platform/secret_store.hpp"
#include "util/log.hpp"

namespace gorc::platform::secret {
namespace {

constexpr const char *kTag = "secret";

Asset_Attr aliasAttr(const std::string &name) {
    Asset_Attr attr{};
    attr.tag = ASSET_TAG_ALIAS;
    attr.value.blob.size = static_cast<uint32_t>(name.size());
    attr.value.blob.data = reinterpret_cast<uint8_t *>(const_cast<char *>(name.data()));
    return attr;
}

Asset_Attr numberAttr(Asset_Tag tag, uint32_t value) {
    Asset_Attr attr{};
    attr.tag = tag;
    attr.value.u32 = value;
    return attr;
}

int mapResult(int32_t result, const char *operation) {
    if (result == ASSET_SUCCESS) return GORC_OK;
    if (result == ASSET_NOT_FOUND) return GORC_ERR_NOT_FOUND;
    log::error(kTag, std::string("Asset Store Kit ") + operation + " 失败：" + std::to_string(result));
    return GORC_ERR_INTERNAL;
}

}  // namespace

int setDirectory(const std::string &) { return GORC_OK; }

int put(const std::string &name, const uint8_t *value, size_t length) {
    Asset_Attr secret{};
    secret.tag = ASSET_TAG_SECRET;
    secret.value.blob.size = static_cast<uint32_t>(length);
    secret.value.blob.data = const_cast<uint8_t *>(value);
    const Asset_Attr attributes[] = {
        aliasAttr(name),
        secret,
        numberAttr(ASSET_TAG_ACCESSIBILITY, ASSET_ACCESSIBILITY_DEVICE_FIRST_UNLOCKED),
        numberAttr(ASSET_TAG_CONFLICT_RESOLUTION, ASSET_CONFLICT_OVERWRITE),
    };
    return mapResult(OH_Asset_Add(attributes, sizeof(attributes) / sizeof(attributes[0])), "写入");
}

int get(const std::string &name, std::vector<uint8_t> &out) {
    const Asset_Attr query[] = {aliasAttr(name), numberAttr(ASSET_TAG_RETURN_TYPE, ASSET_RETURN_ALL)};
    Asset_ResultSet resultSet{};
    const int32_t result = OH_Asset_Query(query, sizeof(query) / sizeof(query[0]), &resultSet);
    if (result != ASSET_SUCCESS) return mapResult(result, "读取");
    int status = GORC_ERR_NOT_FOUND;
    if (resultSet.count > 0) {
        const Asset_Attr *secret = OH_Asset_ParseAttr(resultSet.results, ASSET_TAG_SECRET);
        if (secret != nullptr) {
            out.assign(secret->value.blob.data, secret->value.blob.data + secret->value.blob.size);
            status = GORC_OK;
        } else {
            status = GORC_ERR_INTERNAL;
        }
    }
    OH_Asset_FreeResultSet(&resultSet);
    return status;
}

int remove(const std::string &name) {
    const Asset_Attr query[] = {aliasAttr(name)};
    const int status = mapResult(OH_Asset_Remove(query, 1), "删除");
    return status == GORC_ERR_NOT_FOUND ? GORC_OK : status;
}

}  // namespace gorc::platform::secret
