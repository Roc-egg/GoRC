// macOS 自动解锁（docs/03 §8、ADR-035）：锁屏界面照样接收注入的按键，用已有的“辅助功能”权限输入登录密码。
//
// 最要紧的是不能把密码打进别的窗口：每次发送前都确认屏幕还锁着，整段密码尽量放在一个事件里（最多 20 个字符），
// 用户恰好同时用指纹解锁时，漏进前台窗口的机会最小。
#import <AppKit/AppKit.h>
#import <ApplicationServices/ApplicationServices.h>
#import <IOKit/pwr_mgt/IOPMLib.h>
#import <OpenDirectory/OpenDirectory.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <string>

#include "gorc/engine.h"
#include "session/session_unlock.hpp"
#include "util/log.hpp"

namespace gorc::session {
namespace {

constexpr const char *kTag = "session";
/** CGEventKeyboardSetUnicodeString 单个事件能带的 UTF-16 单元数（系统上限 20）。 */
constexpr NSUInteger kUnicodeChunk = 20;
constexpr CGKeyCode kSpaceKey = 49;
constexpr CGKeyCode kReturnKey = 36;
constexpr useconds_t kPollMicros = 100'000;
constexpr int kWakePolls = 30;    // 3 秒
constexpr int kUnlockPolls = 60;  // 6 秒：密码错误时锁屏界面会先晃动再清空
/** 屏幕刚亮时锁屏界面还没准备好接收按键。 */
constexpr useconds_t kLockScreenReadyMicros = 700'000;

bool locked() {
    NSDictionary *session = CFBridgingRelease(CGSessionCopyCurrentDictionary());
    return [session[@"CGSSessionScreenIsLocked"] boolValue];
}

/** 当前登录的是不是这个用户：快速用户切换后，锁屏界面等的是别人的密码。 */
bool onConsole() {
    NSDictionary *session = CFBridgingRelease(CGSessionCopyCurrentDictionary());
    return [session[(__bridge NSString *)kCGSessionOnConsoleKey] boolValue];
}

bool postKey(CGKeyCode code, const UniChar *characters, NSUInteger count) {
    CGEventSourceRef source = CGEventSourceCreate(kCGEventSourceStateHIDSystemState);
    bool posted = true;
    for (const bool down : {true, false}) {
        CGEventRef event = CGEventCreateKeyboardEvent(source, code, down);
        if (event == nullptr) {
            posted = false;
            break;
        }
        CGEventSetFlags(event, 0);
        if (count > 0) CGEventKeyboardSetUnicodeString(event, count, characters);
        CGEventPost(kCGHIDEventTap, event);
        CFRelease(event);
    }
    if (source != nullptr) CFRelease(source);
    return posted;
}

}  // namespace

bool unlockSupported() { return true; }

int isLocked() {
    @autoreleasepool {
        return locked() ? 1 : 0;
    }
}

int wake() {
    if (!CGDisplayIsAsleep(CGMainDisplayID())) return GORC_OK;
    IOPMAssertionID assertion = kIOPMNullAssertionID;
    if (IOPMAssertionDeclareUserActivity(CFSTR("GoRC remote session"), kIOPMUserActiveLocal, &assertion) != kIOReturnSuccess) {
        return GORC_ERR_INTERNAL;
    }
    bool awake = false;
    for (int i = 0; i < kWakePolls && !awake; ++i) {
        awake = !CGDisplayIsAsleep(CGMainDisplayID());
        usleep(awake ? kLockScreenReadyMicros : kPollMicros);
    }
    // 只借它点亮：不放掉会一直记在系统里（设成“永不关闭显示器”时不会过期）。
    IOPMAssertionRelease(assertion);
    return awake ? GORC_OK : GORC_ERR_TIMEOUT;
}

int checkPassword(const std::string &password) {
    @autoreleasepool {
        NSError *error = nil;
        ODNode *node = [ODNode nodeWithSession:ODSession.defaultSession type:kODNodeTypeAuthentication error:&error];
        ODRecord *user = [node recordWithRecordType:kODRecordTypeUsers name:NSUserName() attributes:nil error:&error];
        if (user == nil) {
            log::warn(kTag, "查不到当前用户（" + std::to_string(static_cast<long>(error.code)) + "）");
            return GORC_ERR_INTERNAL;
        }
        NSString *text = [NSString stringWithUTF8String:password.c_str()];
        if (text == nil) return GORC_ERR_INVALID_ARGUMENT;
        return [user verifyPassword:text error:&error] ? GORC_OK : GORC_ERR_AUTH_FAILED;
    }
}

int unlock(const std::string &password) {
    @autoreleasepool {
        if (!locked()) return GORC_OK;
        if (!onConsole()) return GORC_ERR_INVALID_STATE;
        if (!AXIsProcessTrusted()) return GORC_ERR_PERMISSION_DENIED;
        const int awake = wake();
        if (awake != GORC_OK) return awake;
        NSString *text = [NSString stringWithUTF8String:password.c_str()];
        if (text == nil) return GORC_ERR_INVALID_ARGUMENT;
        for (NSUInteger offset = 0; offset < text.length;) {
            NSUInteger count = std::min<NSUInteger>(kUnicodeChunk, text.length - offset);
            if (offset + count < text.length && CFStringIsSurrogateHighCharacter([text characterAtIndex:offset + count - 1])) --count;
            std::array<UniChar, kUnicodeChunk> chunk{};
            [text getCharacters:chunk.data() range:NSMakeRange(offset, count)];
            if (!locked()) return GORC_OK;  // 用户自己先解开了
            const bool posted = postKey(kSpaceKey, chunk.data(), count);
            chunk.fill(0);
            if (!posted) return GORC_ERR_INTERNAL;
            offset += count;
        }
        if (!locked()) return GORC_OK;
        if (!postKey(kReturnKey, nullptr, 0)) return GORC_ERR_INTERNAL;
        for (int i = 0; i < kUnlockPolls; ++i) {
            if (!locked()) return GORC_OK;
            usleep(kPollMicros);
        }
        return GORC_ERR_AUTH_FAILED;
    }
}

}  // namespace gorc::session
