// Windows：登记一个“系统要醒着”的电源请求，屏幕照常熄灭；powercfg /requests 里看得到。用户自己选睡眠不受影响。
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <mutex>
#include <string>

#include "gorc/engine.h"
#include "power/keep_awake.hpp"
#include "util/log.hpp"

namespace gorc::power {
namespace {

std::mutex mutex;
HANDLE request = nullptr;

bool onMains() {
    SYSTEM_POWER_STATUS status{};
    // 说不准时（台式机的 255）按接着电源算。
    return !GetSystemPowerStatus(&status) || status.ACLineStatus != 0;
}

int fail(const char *operation) {
    log::warn("power", std::string(operation) + " 失败，GetLastError=" + std::to_string(GetLastError()));
    return GORC_ERR_INTERNAL;
}

}  // namespace

int setKeepAwake(bool wanted) {
    std::lock_guard<std::mutex> lock(mutex);
    const bool hold = wanted && onMains();
    if (hold == (request != nullptr)) return GORC_OK;
    if (!hold) {
        PowerClearRequest(request, PowerRequestSystemRequired);
        CloseHandle(request);
        request = nullptr;
        return GORC_OK;
    }
    wchar_t reason[] = L"GoRC is waiting for remote control";
    REASON_CONTEXT context{};
    context.Version = POWER_REQUEST_CONTEXT_VERSION;
    context.Flags = POWER_REQUEST_CONTEXT_SIMPLE_STRING;
    context.Reason.SimpleReasonString = reason;
    const HANDLE created = PowerCreateRequest(&context);
    if (created == INVALID_HANDLE_VALUE) return fail("PowerCreateRequest");
    if (!PowerSetRequest(created, PowerRequestSystemRequired)) {
        const int result = fail("PowerSetRequest");
        CloseHandle(created);
        return result;
    }
    request = created;
    return GORC_OK;
}

}  // namespace gorc::power
