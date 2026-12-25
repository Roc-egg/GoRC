// 门户会话的建立过程（https://flatpak.github.io/xdg-desktop-portal/）：
//   RemoteDesktop.CreateSession → SelectDevices → ScreenCast.SelectSources → RemoteDesktop.Start（这一步弹窗）
//   → 得到各显示器的 PipeWire 节点；画面再经 ScreenCast.OpenPipeWireRemote 取。
// 每一步都是“发请求、等 Response 信号”。全部在自己的线程与 GMainContext 上，不依赖宿主的主循环（JVM 没有 GLib 主循环）。
#include "platform/linux/portal_session.hpp"

#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <mutex>
#include <thread>

#include "util/log.hpp"

namespace gorc::linux_desktop {
namespace {

constexpr const char *kTag = "portal";
constexpr const char *kName = "org.freedesktop.portal.Desktop";
constexpr const char *kPath = "/org/freedesktop/portal/desktop";
constexpr const char *kRemoteDesktop = "org.freedesktop.portal.RemoteDesktop";
constexpr const char *kScreenCast = "org.freedesktop.portal.ScreenCast";
constexpr const char *kTokenFile = "portal-session";

constexpr guint32 kKeyboard = 1;
constexpr guint32 kPointer = 2;
constexpr guint32 kMonitors = 1;
constexpr guint32 kCursorEmbedded = 2;
/** 一直有效，直到用户在系统设置里撤销。 */
constexpr guint32 kPersistUntilRevoked = 2;
/** RemoteDesktop 接口从第 2 版起能保存授权（xdg-desktop-portal 1.18，Ubuntu 24.04）。 */
constexpr guint32 kPersistVersion = 2;
constexpr int kCallTimeoutMillis = 10000;
constexpr int kNotifyTimeoutMillis = 1000;
/** 用户在弹窗前考虑的时间。 */
constexpr gint64 kAnswerTimeoutMicros = 5 * 60 * G_USEC_PER_SEC;

std::string describe(GError *&error) {
    std::string text = error != nullptr ? error->message : "未知原因";
    g_clear_error(&error);
    return text;
}

}  // namespace

struct PortalSession::State {
    GDBusConnection *connection = nullptr;  // 工作线程建立后不再变
    GMainContext *context = nullptr;
    std::atomic<bool> active{false};
    std::atomic<bool> pending{false};
    std::atomic<bool> cancelled{false};
    std::atomic<bool> control{false};
    unsigned tokens = 0;  // 只在工作线程上用
    guint closedSignal = 0;

    std::mutex mutex;
    std::string session;                // mutex 保护
    std::vector<PortalStream> streams;  // mutex 保护
    std::string directory;              // mutex 保护

    struct Event {
        const char *method;
        GVariant *arguments;
        bool motion;
    };
    std::mutex sendMutex;
    std::condition_variable sendSignal;
    std::deque<Event> events;  // sendMutex 保护
    bool sending = false;      // sendMutex 保护
    bool sendFailed = false;   // 只在 sender 线程上用

    std::string sessionPath() {
        std::lock_guard<std::mutex> lock(mutex);
        return session;
    }

    std::string tokenPath() {
        std::lock_guard<std::mutex> lock(mutex);
        return directory.empty() ? std::string() : directory + "/" + kTokenFile;
    }

    std::string loadToken() {
        const std::string path = tokenPath();
        if (path.empty()) return {};
        std::ifstream file(path);
        std::string token;
        std::getline(file, token);
        return token;
    }

    /** 凭据只能用一次，每次授权后换成新的；拿着它就能不弹窗地共享屏幕，所以只给本人读。 */
    void saveToken(const std::string &token) {
        const std::string path = tokenPath();
        if (path.empty()) return;
        if (token.empty()) {
            std::remove(path.c_str());
            return;
        }
        {
            // 应用第一次保存设置之前，数据目录可能还不存在。
            std::lock_guard<std::mutex> lock(mutex);
            g_mkdir_with_parents(directory.c_str(), 0700);
        }
        const mode_t previous = umask(0077);
        {
            std::ofstream file(path, std::ios::trunc);
            file << token << '\n';
        }
        umask(previous);
        chmod(path.c_str(), 0600);
    }

    GVariant *call(const char *interface, const char *method, GVariant *arguments, const char *reply) {
        GError *error = nullptr;
        GVariant *result = g_dbus_connection_call_sync(connection, kName, kPath, interface, method, arguments,
                                                       reply != nullptr ? G_VARIANT_TYPE(reply) : nullptr, G_DBUS_CALL_FLAGS_NONE,
                                                       kCallTimeoutMillis, nullptr, &error);
        if (result == nullptr) log::warn(kTag, std::string(method) + " 失败：" + describe(error));
        return result;
    }

    guint32 property(const char *interface, const char *name) {
        GVariant *reply = g_dbus_connection_call_sync(connection, kName, kPath, "org.freedesktop.DBus.Properties", "Get",
                                                      g_variant_new("(ss)", interface, name), G_VARIANT_TYPE("(v)"),
                                                      G_DBUS_CALL_FLAGS_NONE, kCallTimeoutMillis, nullptr, nullptr);
        if (reply == nullptr) return 0;
        GVariant *boxed = nullptr;
        g_variant_get(reply, "(v)", &boxed);
        const guint32 value = g_variant_is_of_type(boxed, G_VARIANT_TYPE_UINT32) ? g_variant_get_uint32(boxed) : 0;
        g_variant_unref(boxed);
        g_variant_unref(reply);
        return value;
    }

    struct Response {
        bool received = false;
        guint32 code = 2;
        GVariant *results = nullptr;
    };

    static void onResponse(GDBusConnection *, const gchar *, const gchar *, const gchar *, const gchar *, GVariant *parameters,
                           gpointer data) {
        auto *response = static_cast<Response *>(data);
        if (response->received) return;
        g_variant_get(parameters, "(u@a{sv})", &response->code, &response->results);
        response->received = true;
    }

    /**
     * 发一个请求并等它的 Response。arguments 由 build 用本次的 handle_token 构造。
     * 成功返回结果（调用方释放），用户拒绝、取消、出错返回 nullptr。
     */
    template <typename Build>
    GVariant *request(const char *interface, const char *method, Build build) {
        const std::string token = "gorc" + std::to_string(getpid()) + "_" + std::to_string(++tokens);
        std::string sender = g_dbus_connection_get_unique_name(connection);
        sender.erase(0, 1);
        for (char &c : sender) {
            if (c == '.') c = '_';
        }
        const std::string path = std::string(kPath) + "/request/" + sender + "/" + token;
        Response response;
        // 先订阅再发请求：门户可能立刻就答复。
        const guint subscription =
            g_dbus_connection_signal_subscribe(connection, kName, "org.freedesktop.portal.Request", "Response", path.c_str(), nullptr,
                                               G_DBUS_SIGNAL_FLAGS_NONE, onResponse, &response, nullptr);
        GVariant *handle = call(interface, method, build(token), "(o)");
        if (handle != nullptr) {
            g_variant_unref(handle);
            const gint64 deadline = g_get_monotonic_time() + kAnswerTimeoutMicros;
            while (!response.received && !cancelled.load() && g_get_monotonic_time() < deadline) {
                if (!g_main_context_iteration(context, FALSE)) g_usleep(20000);
            }
            if (!response.received) {
                g_dbus_connection_call(connection, kName, path.c_str(), "org.freedesktop.portal.Request", "Close", nullptr, nullptr,
                                       G_DBUS_CALL_FLAGS_NONE, -1, nullptr, nullptr, nullptr);
            }
        }
        g_dbus_connection_signal_unsubscribe(connection, subscription);
        if (response.received && response.code == 0) return response.results;
        if (response.results != nullptr) g_variant_unref(response.results);
        if (response.received) log::info(kTag, std::string(method) + (response.code == 1 ? "：用户没有允许" : "：系统结束了请求"));
        return nullptr;
    }

    static void addToken(GVariantBuilder &options, const std::string &token) {
        g_variant_builder_add(&options, "{sv}", "handle_token", g_variant_new_string(token.c_str()));
    }

    static void onClosed(GDBusConnection *, const gchar *, const gchar *path, const gchar *, const gchar *, GVariant *, gpointer data) {
        auto *self = static_cast<State *>(data);
        if (self->sessionPath() != path) return;
        log::info(kTag, "系统结束了屏幕共享");
        self->forget();
    }

    void forget() {
        active = false;
        control = false;
        if (closedSignal != 0) g_dbus_connection_signal_unsubscribe(connection, closedSignal);
        closedSignal = 0;
        std::lock_guard<std::mutex> lock(mutex);
        session.clear();
        streams.clear();
    }

    void closeSession() {
        drain();
        const std::string path = sessionPath();
        if (!path.empty()) {
            g_dbus_connection_call(connection, kName, path.c_str(), "org.freedesktop.portal.Session", "Close", nullptr, nullptr,
                                   G_DBUS_CALL_FLAGS_NONE, -1, nullptr, nullptr, nullptr);
        }
        forget();
    }

    bool establish() {
        const bool canPersist = property(kRemoteDesktop, "version") >= kPersistVersion;
        GVariant *created = request(kRemoteDesktop, "CreateSession", [](const std::string &token) {
            GVariantBuilder options;
            g_variant_builder_init(&options, G_VARIANT_TYPE_VARDICT);
            addToken(options, token);
            g_variant_builder_add(&options, "{sv}", "session_handle_token", g_variant_new_string(("s" + token).c_str()));
            return g_variant_new("(a{sv})", &options);
        });
        if (created == nullptr) return false;
        const gchar *handle = nullptr;
        // 规范写的是对象路径，各实现实际给的是字符串，两种都收。
        if (!g_variant_lookup(created, "session_handle", "&s", &handle)) g_variant_lookup(created, "session_handle", "&o", &handle);
        const std::string path = handle != nullptr ? handle : "";
        g_variant_unref(created);
        if (path.empty()) return false;
        {
            std::lock_guard<std::mutex> lock(mutex);
            session = path;
        }
        closedSignal = g_dbus_connection_signal_subscribe(connection, kName, "org.freedesktop.portal.Session", "Closed", path.c_str(),
                                                          nullptr, G_DBUS_SIGNAL_FLAGS_NONE, onClosed, this, nullptr);

        const std::string saved = canPersist ? loadToken() : std::string();
        GVariant *devices = request(kRemoteDesktop, "SelectDevices", [&](const std::string &token) {
            GVariantBuilder options;
            g_variant_builder_init(&options, G_VARIANT_TYPE_VARDICT);
            addToken(options, token);
            g_variant_builder_add(&options, "{sv}", "types", g_variant_new_uint32(kKeyboard | kPointer));
            if (canPersist) g_variant_builder_add(&options, "{sv}", "persist_mode", g_variant_new_uint32(kPersistUntilRevoked));
            if (!saved.empty()) g_variant_builder_add(&options, "{sv}", "restore_token", g_variant_new_string(saved.c_str()));
            return g_variant_new("(oa{sv})", path.c_str(), &options);
        });
        if (devices == nullptr) return false;
        g_variant_unref(devices);

        const bool embedded = (property(kScreenCast, "AvailableCursorModes") & kCursorEmbedded) != 0;
        GVariant *sources = request(kScreenCast, "SelectSources", [&](const std::string &token) {
            GVariantBuilder options;
            g_variant_builder_init(&options, G_VARIANT_TYPE_VARDICT);
            addToken(options, token);
            g_variant_builder_add(&options, "{sv}", "types", g_variant_new_uint32(kMonitors));
            g_variant_builder_add(&options, "{sv}", "multiple", g_variant_new_boolean(TRUE));
            if (embedded) g_variant_builder_add(&options, "{sv}", "cursor_mode", g_variant_new_uint32(kCursorEmbedded));
            return g_variant_new("(oa{sv})", path.c_str(), &options);
        });
        if (sources == nullptr) return false;
        g_variant_unref(sources);

        log::info(kTag, saved.empty() ? "等待用户在系统弹窗里允许共享屏幕" : "用保存的授权共享屏幕");
        GVariant *started = request(kRemoteDesktop, "Start", [&](const std::string &token) {
            GVariantBuilder options;
            g_variant_builder_init(&options, G_VARIANT_TYPE_VARDICT);
            addToken(options, token);
            return g_variant_new("(osa{sv})", path.c_str(), "", &options);
        });
        if (started == nullptr) return false;
        const bool usable = readStarted(started, canPersist);
        g_variant_unref(started);
        return usable;
    }

    bool readStarted(GVariant *started, bool canPersist) {
        guint32 devices = 0;
        g_variant_lookup(started, "devices", "u", &devices);
        control = (devices & kPointer) != 0;
        if (canPersist) {
            const gchar *token = nullptr;
            // 用户在弹窗里没有选择“记住”时不会给新的凭据，旧的也已经失效。
            // 只允许看、没有打开“允许远程操作”时不记住：否则以后都不再弹窗，用户没有机会打开它。
            const bool given = g_variant_lookup(started, "restore_token", "&s", &token) != FALSE;
            saveToken(given && control.load() ? token : "");
        }
        std::vector<PortalStream> found;
        GVariant *list = g_variant_lookup_value(started, "streams", G_VARIANT_TYPE("a(ua{sv})"));
        if (list != nullptr) {
            GVariantIter iterator;
            g_variant_iter_init(&iterator, list);
            guint32 node = 0;
            GVariant *properties = nullptr;
            while (g_variant_iter_next(&iterator, "(u@a{sv})", &node, &properties)) {
                PortalStream stream;
                stream.id = static_cast<int64_t>(found.size()) + 1;
                stream.node = node;
                g_variant_lookup(properties, "position", "(ii)", &stream.x, &stream.y);
                g_variant_lookup(properties, "size", "(ii)", &stream.width, &stream.height);
                g_variant_unref(properties);
                stream.inputWidth = stream.width;
                stream.inputHeight = stream.height;
                found.push_back(stream);
            }
            g_variant_unref(list);
        }
        log::info(kTag, "已允许共享 " + std::to_string(found.size()) + " 块显示器" + (control.load() ? "" : "，不允许操作"));
        if (found.empty()) return false;
        std::lock_guard<std::mutex> lock(mutex);
        streams = std::move(found);
        return true;
    }

    /**
     * 逐事件的调用由 sender 线程一个个发，等到答复再发下一个：门户用线程池处理请求，几个同时在路上时会乱序，
     * 打字会串位、松开会跑到按下前面。调用方不等。指针移动只留最新的一次，来不及发的旧位置没有意义。
     */
    void notify(const char *method, GVariant *arguments, bool motion = false) {
        g_variant_ref_sink(arguments);
        {
            std::lock_guard<std::mutex> lock(sendMutex);
            if (motion && !events.empty() && events.back().motion) {
                g_variant_unref(events.back().arguments);
                events.pop_back();
            }
            events.push_back({method, arguments, motion});
        }
        sendSignal.notify_all();
    }

    void sendLoop() {
        std::unique_lock<std::mutex> lock(sendMutex);
        while (true) {
            sendSignal.wait(lock, [this] { return !events.empty(); });
            const Event event = events.front();
            events.pop_front();
            sending = true;
            lock.unlock();
            GError *error = nullptr;
            GVariant *reply = g_dbus_connection_call_sync(connection, kName, kPath, kRemoteDesktop, event.method, event.arguments, nullptr,
                                                          G_DBUS_CALL_FLAGS_NONE, kNotifyTimeoutMillis, nullptr, &error);
            if (reply != nullptr) g_variant_unref(reply);
            // 只记第一次：逐事件的失败会刷屏。
            if (error != nullptr && !sendFailed) log::warn(kTag, std::string(event.method) + " 失败：" + error->message);
            sendFailed = sendFailed || error != nullptr;
            g_clear_error(&error);
            g_variant_unref(event.arguments);
            lock.lock();
            sending = false;
            if (events.empty()) sendSignal.notify_all();
        }
    }

    /** 会话关闭前把还没发的送完：里面有松开按键，漏了的话那个键会一直按着。 */
    void drain() {
        std::unique_lock<std::mutex> lock(sendMutex);
        sendSignal.wait_for(lock, std::chrono::milliseconds(kNotifyTimeoutMillis), [this] { return events.empty() && !sending; });
    }

    static GVariant *noOptions() { return g_variant_new_array(G_VARIANT_TYPE("{sv}"), nullptr, 0); }
};

PortalSession &PortalSession::instance() {
    static auto *session = new PortalSession();
    return *session;
}

PortalSession::PortalSession() : state_(new State()) {
    state_->context = g_main_context_new();
    std::thread([state = state_] {
        g_main_context_push_thread_default(state->context);
        // 一直转着：系统或用户随时可能结束共享。
        GMainLoop *loop = g_main_loop_new(state->context, FALSE);
        g_main_loop_run(loop);
    }).detach();
    std::thread([state = state_] { state->sendLoop(); }).detach();
}

bool PortalSession::active() { return state_->active.load(); }

void PortalSession::request() {
    if (state_->active.load() || state_->pending.exchange(true)) return;
    state_->cancelled = false;
    g_main_context_invoke(
        state_->context,
        [](gpointer data) -> gboolean {
            auto *state = static_cast<State *>(data);
            if (state->connection == nullptr) {
                GError *error = nullptr;
                state->connection = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, &error);
                if (state->connection == nullptr) log::warn(kTag, "连不上会话总线：" + describe(error));
                else g_dbus_connection_set_exit_on_close(state->connection, FALSE);
            }
            if (state->connection != nullptr) {
                if (state->establish() && !state->cancelled.load()) state->active = true;
                else state->closeSession();
            }
            state->pending = false;
            return G_SOURCE_REMOVE;
        },
        state_);
}

void PortalSession::close() {
    state_->cancelled = true;
    if (!state_->active.load()) return;
    state_->active = false;
    g_main_context_invoke(
        state_->context,
        [](gpointer data) -> gboolean {
            static_cast<State *>(data)->closeSession();
            log::info(kTag, "已收回屏幕共享");
            return G_SOURCE_REMOVE;
        },
        state_);
}

std::vector<PortalStream> PortalSession::streams() {
    std::lock_guard<std::mutex> lock(state_->mutex);
    return state_->streams;
}

void PortalSession::setFrameSize(uint32_t node, int width, int height) {
    static const bool pixels = [] {
        const char *desktop = std::getenv("XDG_CURRENT_DESKTOP");
        return desktop != nullptr && std::strstr(desktop, "GNOME") != nullptr;
    }();
    if (!pixels) return;
    std::lock_guard<std::mutex> lock(state_->mutex);
    for (PortalStream &stream : state_->streams) {
        if (stream.node != node) continue;
        stream.inputWidth = width;
        stream.inputHeight = height;
    }
}

int PortalSession::openPipeWire() {
    if (!active()) return -1;
    GError *error = nullptr;
    GUnixFDList *descriptors = nullptr;
    GVariant *reply = g_dbus_connection_call_with_unix_fd_list_sync(
        state_->connection, kName, kPath, kScreenCast, "OpenPipeWireRemote",
        g_variant_new("(o@a{sv})", state_->sessionPath().c_str(), State::noOptions()), G_VARIANT_TYPE("(h)"), G_DBUS_CALL_FLAGS_NONE,
        kCallTimeoutMillis, nullptr, &descriptors, nullptr, &error);
    if (reply == nullptr) {
        log::warn(kTag, "打不开 PipeWire：" + describe(error));
        return -1;
    }
    gint32 index = -1;
    g_variant_get(reply, "(h)", &index);
    const int descriptor = descriptors != nullptr ? g_unix_fd_list_get(descriptors, index, nullptr) : -1;
    if (descriptors != nullptr) g_object_unref(descriptors);
    g_variant_unref(reply);
    return descriptor;
}

bool PortalSession::canControl() { return active() && state_->control.load(); }

void PortalSession::pointer(uint32_t node, double x, double y) {
    if (!canControl()) return;
    state_->notify("NotifyPointerMotionAbsolute",
                   g_variant_new("(o@a{sv}udd)", state_->sessionPath().c_str(), State::noOptions(), node, x, y), true);
}

void PortalSession::button(int code, bool pressed) {
    if (!canControl()) return;
    state_->notify("NotifyPointerButton",
                   g_variant_new("(o@a{sv}iu)", state_->sessionPath().c_str(), State::noOptions(), code, pressed ? 1u : 0u));
}

void PortalSession::axis(double deltaX, double deltaY) {
    if (!canControl()) return;
    state_->notify("NotifyPointerAxis",
                   g_variant_new("(o@a{sv}dd)", state_->sessionPath().c_str(), State::noOptions(), deltaX, deltaY));
}

void PortalSession::axisSteps(int axis, int steps) {
    if (!canControl()) return;
    state_->notify("NotifyPointerAxisDiscrete", g_variant_new("(o@a{sv}ui)", state_->sessionPath().c_str(), State::noOptions(),
                                                              static_cast<guint32>(axis), steps));
}

void PortalSession::keycode(int code, bool pressed) {
    if (!canControl()) return;
    state_->notify("NotifyKeyboardKeycode",
                   g_variant_new("(o@a{sv}iu)", state_->sessionPath().c_str(), State::noOptions(), code, pressed ? 1u : 0u));
}

void PortalSession::setDirectory(const std::string &directory) {
    std::lock_guard<std::mutex> lock(state_->mutex);
    state_->directory = directory;
}

}  // namespace gorc::linux_desktop
