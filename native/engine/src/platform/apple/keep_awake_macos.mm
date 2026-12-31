// macOS：占住“空闲时不要睡眠”，屏幕照常熄灭。合上盖子、用户自己选睡眠不受影响。
#import <Foundation/Foundation.h>
#include <IOKit/ps/IOPowerSources.h>
#include <IOKit/pwr_mgt/IOPMLib.h>

#include <mutex>

#include "gorc/engine.h"
#include "power/keep_awake.hpp"
#include "util/log.hpp"

namespace gorc::power {
namespace {

std::mutex mutex;
IOPMAssertionID assertion = kIOPMNullAssertionID;

bool onMains() {
    CFTypeRef info = IOPSCopyPowerSourcesInfo();
    if (info == nullptr) return true;
    CFStringRef type = IOPSGetProvidingPowerSourceType(info);
    const bool mains = type == nullptr || CFStringCompare(type, CFSTR(kIOPMACPowerKey), 0) == kCFCompareEqualTo;
    CFRelease(info);
    return mains;
}

}  // namespace

int setKeepAwake(bool wanted) {
    std::lock_guard<std::mutex> lock(mutex);
    const bool hold = wanted && onMains();
    if (hold == (assertion != kIOPMNullAssertionID)) return GORC_OK;
    if (!hold) {
        IOPMAssertionRelease(assertion);
        assertion = kIOPMNullAssertionID;
        return GORC_OK;
    }
    const IOReturn result = IOPMAssertionCreateWithName(kIOPMAssertPreventUserIdleSystemSleep, kIOPMAssertionLevelOn,
                                                        CFSTR("GoRC: waiting for remote control"), &assertion);
    if (result == kIOReturnSuccess) return GORC_OK;
    assertion = kIOPMNullAssertionID;
    log::warn("power", "不能阻止电脑睡眠，IOReturn=" + std::to_string(result));
    return GORC_ERR_INTERNAL;
}

}  // namespace gorc::power
