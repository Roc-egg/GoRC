#include "util/log.hpp"

#include <atomic>
#include <cctype>
#include <mutex>
#include <vector>

#include "gorc/engine.h"

namespace gorc::log {
namespace {

struct Sink {
    gorc_log_callback callback = nullptr;
    void *user = nullptr;
};

// 回调在持锁状态下调用：gorc_set_log_callback 返回后，旧的 user 指针（如 JNI 全局引用）保证不再被使用。
std::mutex sinkMutex;
Sink sink;
std::atomic<bool> hasSink{false};
std::atomic<int> minLevel{GORC_LOG_INFO};

bool isAddressChar(char c) {
    return std::isxdigit(static_cast<unsigned char>(c)) != 0 || c == ':' || c == '.';
}

std::vector<std::string> split(const std::string &text, char separator) {
    std::vector<std::string> parts;
    std::string current;
    for (char c : text) {
        if (c == separator) {
            parts.push_back(current);
            current.clear();
        } else {
            current.push_back(c);
        }
    }
    parts.push_back(current);
    return parts;
}

bool isDecimalOctet(const std::string &part) {
    if (part.empty() || part.size() > 3) return false;
    for (char c : part) {
        if (std::isdigit(static_cast<unsigned char>(c)) == 0) return false;
    }
    return std::stoi(part) <= 255;
}

bool isIpv4(const std::string &token) {
    const auto parts = split(token, '.');
    if (parts.size() != 4) return false;
    for (const auto &part : parts) {
        if (!isDecimalOctet(part)) return false;
    }
    return true;
}

std::string redactIpv4(const std::string &token) {
    const auto parts = split(token, '.');
    return parts[0] + "." + parts[1] + ".x.x";
}

bool isHexGroup(const std::string &group) {
    if (group.empty() || group.size() > 4) return false;
    for (char c : group) {
        if (std::isxdigit(static_cast<unsigned char>(c)) == 0) return false;
    }
    return true;
}

// 严格按 IPv6 文本格式判断：每组 1–4 位十六进制，最多一个 "::"，末组可以是点分 IPv4；
// 不带 "::" 时必须正好 8 组。这样时间（12:34:56）和 DTLS 指纹（AB:CD:…）都不会被误判。
bool isIpv6(const std::string &token) {
    size_t colons = 0;
    for (char c : token) {
        if (c == ':') ++colons;
    }
    if (colons < 2) return false;
    const auto compressed = token.find("::");
    if (compressed != std::string::npos && token.find("::", compressed + 1) != std::string::npos) return false;
    const auto groups = split(token, ':');
    size_t nonEmpty = 0;
    for (size_t index = 0; index < groups.size(); ++index) {
        const auto &group = groups[index];
        if (group.empty()) continue;
        const bool last = index + 1 == groups.size();
        if (last && group.find('.') != std::string::npos) {
            if (!isIpv4(group)) return false;
        } else if (!isHexGroup(group)) {
            return false;
        }
        ++nonEmpty;
    }
    return compressed != std::string::npos ? nonEmpty >= 1 : groups.size() == 8;
}

std::string redactIpv6(const std::string &token) {
    if (token.rfind("::", 0) == 0) return "::x";
    const auto groups = split(token, ':');
    std::string head = groups[0];
    if (groups.size() > 1 && !groups[1].empty()) head += ":" + groups[1];
    return head + ":x:x";
}

std::string redactToken(const std::string &token) {
    if (isIpv6(token)) return redactIpv6(token);
    if (isIpv4(token)) return redactIpv4(token);
    // “地址:端口”形式：只打码地址部分，端口不敏感且便于排查。
    const auto colon = token.rfind(':');
    if (colon != std::string::npos && isIpv4(token.substr(0, colon))) {
        return redactIpv4(token.substr(0, colon)) + token.substr(colon);
    }
    return token;
}

bool isIdentifierChar(char c) { return std::isalnum(static_cast<unsigned char>(c)) != 0 || c == '_'; }

}  // namespace

std::string redactAddresses(const std::string &text) {
    std::string result;
    result.reserve(text.size());
    size_t i = 0;
    while (i < text.size()) {
        if (!isAddressChar(text[i])) {
            result.push_back(text[i++]);
            continue;
        }
        size_t end = i;
        while (end < text.size() && isAddressChar(text[end])) ++end;
        std::string token = text.substr(i, end - i);
        // 两端单独的点或冒号是分隔符（"ip:10.0.0.1"、句末的点），"::" 开头则可能是 IPv6（"::1"）。
        std::string leading;
        while (!token.empty() && (token[0] == '.' || (token[0] == ':' && token.rfind("::", 0) != 0))) {
            leading.push_back(token[0]);
            token.erase(0, 1);
        }
        std::string trailing;
        while (!token.empty() && (token.back() == '.' || token.back() == ':') && token.find("::") == std::string::npos) {
            trailing.insert(trailing.begin(), token.back());
            token.pop_back();
        }
        // 紧挨着字母或下划线的是标识符的一部分（如 C++ 的 rtc::impl），不是地址。
        const char before = leading.empty() ? (i > 0 ? text[i - 1] : ' ') : leading.back();
        const char after = trailing.empty() ? (end < text.size() ? text[end] : ' ') : trailing.front();
        const bool standalone = !isIdentifierChar(before) && !isIdentifierChar(after);
        result += leading;
        result += standalone ? redactToken(token) : token;
        result += trailing;
        i = end;
    }
    return result;
}

bool enabled(Level level) {
    return hasSink.load(std::memory_order_acquire) && static_cast<int>(level) >= minLevel.load(std::memory_order_relaxed);
}

void write(Level level, const char *tag, const std::string &message) {
    if (!enabled(level)) return;
    const std::string redacted = redactAddresses(message);
    std::lock_guard<std::mutex> lock(sinkMutex);
    if (sink.callback != nullptr) {
        sink.callback(static_cast<int>(level), tag, redacted.c_str(), sink.user);
    }
}

void setSink(gorc_log_callback callback, void *user, int level) {
    std::lock_guard<std::mutex> lock(sinkMutex);
    sink.callback = callback;
    sink.user = user;
    minLevel.store(level, std::memory_order_relaxed);
    hasSink.store(callback != nullptr, std::memory_order_release);
}

}  // namespace gorc::log
