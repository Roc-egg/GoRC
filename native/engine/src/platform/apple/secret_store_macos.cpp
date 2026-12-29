// macOS 安全存储：登录钥匙串的通用密码项（服务名 com.go.rc.secret，账户为条目名）。
//
// 不用 data protection 钥匙串（kSecUseDataProtectionKeychain）：它要求应用带钥匙串访问组权限签名，
// 开发运行的 JVM 与未经公证的构建都没有；登录钥匙串由用户登录密码保护，不会经 iCloud 同步，满足 docs/03 §4.1。
#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>

#include <string>

#include "gorc/engine.h"
#include "platform/secret_store.hpp"
#include "util/log.hpp"

namespace gorc::platform::secret {
namespace {

constexpr const char *kTag = "secret";
constexpr const char *kService = "com.go.rc.secret";

/** CoreFoundation 对象的自动释放。 */
template <typename T>
class CfOwned {
public:
    explicit CfOwned(T value) : value_(value) {}
    ~CfOwned() {
        if (value_ != nullptr) CFRelease(value_);
    }
    CfOwned(const CfOwned &) = delete;
    CfOwned &operator=(const CfOwned &) = delete;
    T get() const { return value_; }

private:
    T value_;
};

CFMutableDictionaryRef newQuery(const std::string &name) {
    CFMutableDictionaryRef query =
        CFDictionaryCreateMutable(nullptr, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CfOwned<CFStringRef> service(CFStringCreateWithCString(nullptr, kService, kCFStringEncodingUTF8));
    CfOwned<CFStringRef> account(CFStringCreateWithCString(nullptr, name.c_str(), kCFStringEncodingUTF8));
    CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword);
    CFDictionarySetValue(query, kSecAttrService, service.get());
    CFDictionarySetValue(query, kSecAttrAccount, account.get());
    return query;
}

/**
 * 删除别的版本写的条目：SecItemDelete 只让写它的那一版删（errSecInvalidOwnerEdit），应用更新以后，用户关掉自动解锁，
 * 保存的登录密码就删不掉。旧接口按引用删除没有这个限制，也不弹窗。
 */
OSStatus deleteFromOtherVersion(const std::string &name) {
    CfOwned<CFMutableDictionaryRef> query(newQuery(name));
    CFDictionarySetValue(query.get(), kSecReturnRef, kCFBooleanTrue);
    CFTypeRef found = nullptr;
    const OSStatus status = SecItemCopyMatching(query.get(), &found);
    if (status != errSecSuccess) return status;
    CfOwned<CFTypeRef> item(found);
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    return SecKeychainItemDelete((SecKeychainItemRef) const_cast<void *>(found));
#pragma clang diagnostic pop
}

int mapStatus(OSStatus status, const char *operation) {
    switch (status) {
        case errSecSuccess:
            return GORC_OK;
        case errSecItemNotFound:
            return GORC_ERR_NOT_FOUND;
        case errSecInteractionNotAllowed:
        case errSecNoDefaultKeychain:
        case errSecNotAvailable:
        case errSecAuthFailed:
        case errSecUserCanceled:
            log::warn(kTag, std::string("钥匙串不可用：") + operation + " OSStatus=" + std::to_string(status));
            return GORC_ERR_UNAVAILABLE;
        default:
            log::error(kTag, std::string("钥匙串操作失败：") + operation + " OSStatus=" + std::to_string(status));
            return GORC_ERR_INTERNAL;
    }
}

}  // namespace

int setDirectory(const std::string &) { return GORC_OK; }

int put(const std::string &name, const uint8_t *value, size_t length) {
    CfOwned<CFMutableDictionaryRef> query(newQuery(name));
    CfOwned<CFDataRef> data(CFDataCreate(nullptr, value, static_cast<CFIndex>(length)));
    CfOwned<CFMutableDictionaryRef> update(
        CFDictionaryCreateMutable(nullptr, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks));
    CFDictionarySetValue(update.get(), kSecValueData, data.get());
    // 先更新、不存在再新增：避免“先删后加”之间进程退出导致条目丢失。
    OSStatus status = SecItemUpdate(query.get(), update.get());
    if (status == errSecItemNotFound) {
        CFDictionarySetValue(query.get(), kSecValueData, data.get());
        status = SecItemAdd(query.get(), nullptr);
    }
    return mapStatus(status, "写入");
}

int get(const std::string &name, std::vector<uint8_t> &out) {
    CfOwned<CFMutableDictionaryRef> query(newQuery(name));
    CFDictionarySetValue(query.get(), kSecReturnData, kCFBooleanTrue);
    CFDictionarySetValue(query.get(), kSecMatchLimit, kSecMatchLimitOne);
    CFTypeRef result = nullptr;
    const OSStatus status = SecItemCopyMatching(query.get(), &result);
    if (status != errSecSuccess) return mapStatus(status, "读取");
    CfOwned<CFTypeRef> owned(result);
    if (result == nullptr || CFGetTypeID(result) != CFDataGetTypeID()) return GORC_ERR_INTERNAL;
    const auto data = static_cast<CFDataRef>(result);
    const UInt8 *bytes = CFDataGetBytePtr(data);
    out.assign(bytes, bytes + CFDataGetLength(data));
    return GORC_OK;
}

int remove(const std::string &name) {
    CfOwned<CFMutableDictionaryRef> query(newQuery(name));
    OSStatus status = SecItemDelete(query.get());
    if (status == errSecInvalidOwnerEdit) status = deleteFromOtherVersion(name);
    return status == errSecItemNotFound ? GORC_OK : mapStatus(status, "删除");
}

}  // namespace gorc::platform::secret
