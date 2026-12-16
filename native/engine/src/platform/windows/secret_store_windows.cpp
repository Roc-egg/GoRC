// Windows 安全存储：DPAPI（当前用户）加密，密文写在 <目录>\secrets\<条目名>.bin。
//
// DPAPI 只负责加解密，不负责存放，所以需要 gorc_secret_set_directory 指定应用私有目录（%APPDATA%\GoRC）。
// 条目名作为附加熵参与加密：把 A 的密文文件改名成 B 无法解密，与 Android 实现绑定条目名的做法一致。
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <dpapi.h>

#include <fstream>
#include <iterator>
#include <mutex>
#include <string>

#include "gorc/engine.h"
#include "platform/secret_store.hpp"
#include "util/log.hpp"

namespace gorc::platform::secret {
namespace {

constexpr const char *kTag = "secret";

std::mutex directoryMutex;
std::wstring secretsDirectory;  // 为空表示尚未设置

std::wstring widen(const std::string &text) {
    if (text.empty()) return std::wstring();
    const int size = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()),
                                         nullptr, 0);
    if (size <= 0) return std::wstring();
    std::wstring wide(static_cast<size_t>(size), L'\0');
    MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()), wide.data(), size);
    return wide;
}

std::wstring directory() {
    std::lock_guard<std::mutex> lock(directoryMutex);
    return secretsDirectory;
}

std::wstring pathFor(const std::wstring &dir, const std::string &name) { return dir + L"\\" + widen(name) + L".bin"; }

std::string entropyFor(const std::string &name) { return "gorc-secret-v1:" + name; }

int lastError(const char *operation) {
    log::error(kTag, std::string(operation) + " 失败，GetLastError=" + std::to_string(GetLastError()));
    return GORC_ERR_INTERNAL;
}

}  // namespace

int setDirectory(const std::string &dataDirectory) {
    const std::wstring base = widen(dataDirectory);
    if (base.empty()) return GORC_ERR_INVALID_ARGUMENT;
    const std::wstring dir = base + L"\\secrets";
    CreateDirectoryW(base.c_str(), nullptr);
    if (!CreateDirectoryW(dir.c_str(), nullptr) && GetLastError() != ERROR_ALREADY_EXISTS) {
        return lastError("创建安全存储目录");
    }
    std::lock_guard<std::mutex> lock(directoryMutex);
    secretsDirectory = dir;
    return GORC_OK;
}

int put(const std::string &name, const uint8_t *value, size_t length) {
    const std::wstring dir = directory();
    if (dir.empty()) {
        log::warn(kTag, "尚未设置安全存储目录");
        return GORC_ERR_UNAVAILABLE;
    }
    std::string entropyText = entropyFor(name);
    DATA_BLOB input{static_cast<DWORD>(length), const_cast<BYTE *>(value)};
    DATA_BLOB entropy{static_cast<DWORD>(entropyText.size()), reinterpret_cast<BYTE *>(entropyText.data())};
    DATA_BLOB output{};
    if (!CryptProtectData(&input, L"GoRC", &entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output)) {
        return lastError("CryptProtectData");
    }
    // 先写临时文件再原子替换，避免写到一半断电留下损坏的条目。
    const std::wstring target = pathFor(dir, name);
    const std::wstring temp = target + L".tmp";
    bool written = false;
    {
        std::ofstream file(temp.c_str(), std::ios::binary | std::ios::trunc);
        file.write(reinterpret_cast<const char *>(output.pbData), static_cast<std::streamsize>(output.cbData));
        written = file.good();
    }
    LocalFree(output.pbData);
    if (!written) {
        DeleteFileW(temp.c_str());
        return lastError("写入安全存储文件");
    }
    if (!MoveFileExW(temp.c_str(), target.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        DeleteFileW(temp.c_str());
        return lastError("替换安全存储文件");
    }
    return GORC_OK;
}

int get(const std::string &name, std::vector<uint8_t> &out) {
    const std::wstring dir = directory();
    if (dir.empty()) {
        log::warn(kTag, "尚未设置安全存储目录");
        return GORC_ERR_UNAVAILABLE;
    }
    const std::wstring path = pathFor(dir, name);
    if (GetFileAttributesW(path.c_str()) == INVALID_FILE_ATTRIBUTES) return GORC_ERR_NOT_FOUND;
    std::ifstream file(path.c_str(), std::ios::binary);
    std::vector<uint8_t> encrypted((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    if (!file.good() && !file.eof()) return lastError("读取安全存储文件");

    std::string entropyText = entropyFor(name);
    DATA_BLOB input{static_cast<DWORD>(encrypted.size()), encrypted.data()};
    DATA_BLOB entropy{static_cast<DWORD>(entropyText.size()), reinterpret_cast<BYTE *>(entropyText.data())};
    DATA_BLOB output{};
    if (!CryptUnprotectData(&input, nullptr, &entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output)) {
        // 换了 Windows 账户或文件被篡改：调用方按“条目不可用”处理。
        log::warn(kTag, "解密安全存储条目失败，GetLastError=" + std::to_string(GetLastError()));
        return GORC_ERR_UNAVAILABLE;
    }
    out.assign(output.pbData, output.pbData + output.cbData);
    SecureZeroMemory(output.pbData, output.cbData);
    LocalFree(output.pbData);
    return GORC_OK;
}

int remove(const std::string &name) {
    const std::wstring dir = directory();
    if (dir.empty()) return GORC_ERR_UNAVAILABLE;
    const std::wstring path = pathFor(dir, name);
    if (!DeleteFileW(path.c_str()) && GetLastError() != ERROR_FILE_NOT_FOUND) return lastError("删除安全存储文件");
    return GORC_OK;
}

}  // namespace gorc::platform::secret
