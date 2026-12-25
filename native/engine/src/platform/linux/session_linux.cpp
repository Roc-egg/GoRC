// 会话类型，以及断开后锁屏（docs/01 §8.4、ADR-036）。
#include "platform/linux/session_linux.hpp"

#include <gio/gio.h>

#include <cstdlib>
#include <cstring>
#include <string>

#include "gorc/engine.h"
#include "privacy/privacy_screen.hpp"
#include "util/log.hpp"

namespace gorc::linux_desktop {

bool isWayland() {
    const char *type = std::getenv("XDG_SESSION_TYPE");
    if (type != nullptr && std::strcmp(type, "wayland") == 0) return true;
    if (type != nullptr && std::strcmp(type, "x11") == 0) return false;
    const char *display = std::getenv("WAYLAND_DISPLAY");
    return display != nullptr && *display != '\0';
}

}  // namespace gorc::linux_desktop

namespace gorc::privacy {
namespace {

constexpr const char *kTag = "privacy";
constexpr int kTimeoutMillis = 5000;

bool call(GBusType type, const char *name, const char *path, const char *interface, const char *method) {
    GError *error = nullptr;
    GDBusConnection *connection = g_bus_get_sync(type, nullptr, &error);
    if (connection == nullptr) {
        g_clear_error(&error);
        return false;
    }
    GVariant *reply = g_dbus_connection_call_sync(connection, name, path, interface, method, nullptr, nullptr,
                                                  G_DBUS_CALL_FLAGS_NONE, kTimeoutMillis, nullptr, &error);
    g_object_unref(connection);
    if (reply == nullptr) {
        log::info(kTag, std::string(interface) + " 锁屏没有成功：" + (error != nullptr ? error->message : "未知原因"));
        g_clear_error(&error);
        return false;
    }
    g_variant_unref(reply);
    return true;
}

}  // namespace

// 没有把某个窗口排除在采集之外的通用办法（ADR-036），所以没有隐私屏。
bool supported() { return false; }
int show(const std::vector<Cover> &) { return GORC_ERR_NOT_SUPPORTED; }
int hide() { return GORC_ERR_NOT_SUPPORTED; }

bool lockSupported() { return true; }

int lockSession() {
    // logind 会通知桌面环境锁屏，GNOME、KDE 等都支持；锁自己的会话不需要授权。没有 logind 时直接找屏保服务。
    if (call(G_BUS_TYPE_SYSTEM, "org.freedesktop.login1", "/org/freedesktop/login1/session/auto",
             "org.freedesktop.login1.Session", "Lock")) {
        return GORC_OK;
    }
    if (call(G_BUS_TYPE_SESSION, "org.gnome.ScreenSaver", "/org/gnome/ScreenSaver", "org.gnome.ScreenSaver", "Lock")) {
        return GORC_OK;
    }
    return call(G_BUS_TYPE_SESSION, "org.freedesktop.ScreenSaver", "/org/freedesktop/ScreenSaver",
                "org.freedesktop.ScreenSaver", "Lock")
               ? GORC_OK
               : GORC_ERR_UNAVAILABLE;
}

}  // namespace gorc::privacy
