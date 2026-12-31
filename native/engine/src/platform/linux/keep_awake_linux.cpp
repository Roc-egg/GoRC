// Linux：请 GNOME 的会话管理器不要自动挂起，屏幕照常熄灭；用户自己选挂起不受影响。
// 占用跟着 D-Bus 连接走，进程退出就放开，所以连接一直留着。别的桌面没有这个服务，返回不支持。
#include <dirent.h>
#include <gio/gio.h>

#include <fstream>
#include <mutex>
#include <string>

#include "gorc/engine.h"
#include "power/keep_awake.hpp"
#include "util/log.hpp"

namespace gorc::power {
namespace {

constexpr const char *kName = "org.gnome.SessionManager";
constexpr const char *kPath = "/org/gnome/SessionManager";
constexpr guint32 kInhibitSuspend = 4;
constexpr int kTimeoutMillis = 5000;

std::mutex mutex;
GDBusConnection *connection = nullptr;
bool held = false;
guint32 cookie = 0;

std::string readLine(const std::string &path) {
    std::ifstream file(path);
    std::string line;
    std::getline(file, line);
    return line;
}

/** 有外接电源的条目就看它通没通电；一个都没有的是台式机。 */
bool onMains() {
    const std::string root = "/sys/class/power_supply";
    DIR *directory = opendir(root.c_str());
    if (directory == nullptr) return true;
    bool found = false;
    bool online = false;
    while (const dirent *entry = readdir(directory)) {
        if (entry->d_name[0] == '.') continue;
        const std::string supply = root + "/" + entry->d_name;
        if (readLine(supply + "/type") != "Mains") continue;
        found = true;
        online = online || readLine(supply + "/online") == "1";
    }
    closedir(directory);
    return !found || online;
}

GVariant *call(const char *method, GVariant *arguments, const char *replyType) {
    GError *error = nullptr;
    if (connection == nullptr) connection = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, &error);
    GVariant *reply = nullptr;
    if (connection != nullptr) {
        reply = g_dbus_connection_call_sync(connection, kName, kPath, kName, method, arguments, G_VARIANT_TYPE(replyType),
                                            G_DBUS_CALL_FLAGS_NONE, kTimeoutMillis, nullptr, &error);
    } else {
        g_variant_unref(g_variant_ref_sink(arguments));
    }
    if (reply == nullptr) {
        log::info("power", std::string("会话管理器没有答应：") + (error != nullptr ? error->message : "未知原因"));
        g_clear_error(&error);
    }
    return reply;
}

}  // namespace

int setKeepAwake(bool wanted) {
    std::lock_guard<std::mutex> lock(mutex);
    const bool hold = wanted && onMains();
    if (hold == held) return GORC_OK;
    if (!hold) {
        if (GVariant *reply = call("Uninhibit", g_variant_new("(u)", cookie), "()")) g_variant_unref(reply);
        held = false;
        return GORC_OK;
    }
    GVariant *reply = call("Inhibit", g_variant_new("(susu)", "GoRC", 0U, "Waiting for remote control", kInhibitSuspend), "(u)");
    if (reply == nullptr) return GORC_ERR_NOT_SUPPORTED;
    g_variant_get(reply, "(u)", &cookie);
    g_variant_unref(reply);
    held = true;
    return GORC_OK;
}

}  // namespace gorc::power
