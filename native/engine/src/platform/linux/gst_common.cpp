#include "platform/linux/gst_common.hpp"

#include <cstdlib>

#include "util/log.hpp"

namespace gorc::gst {
namespace {

constexpr const char *kTag = "gst";

bool initialize() {
    // 画面窗口总是 X11 的（AWT 在 Wayland 会话里运行在 XWayland 上）；不指定时 glimagesink 会选 Wayland，
    // 把 X11 窗口编号当成 wl_surface 用而崩溃。用户自己设了就尊重。
    setenv("GST_GL_WINDOW", "x11", 0);
    GError *error = nullptr;
    if (gst_init_check(nullptr, nullptr, &error) == FALSE) {
        log::warn(kTag, std::string("GStreamer 初始化失败：") + (error != nullptr ? error->message : "未知原因"));
        g_clear_error(&error);
        return false;
    }
    guint major = 0;
    guint minor = 0;
    guint micro = 0;
    guint nano = 0;
    gst_version(&major, &minor, &micro, &nano);
    log::info(kTag, "GStreamer " + std::to_string(major) + "." + std::to_string(minor) + "." + std::to_string(micro));
    return true;
}

}  // namespace

bool ready() {
    static const bool result = initialize();
    return result;
}

bool available(const char *element) {
    if (!ready()) return false;
    GstElementFactory *factory = gst_element_factory_find(element);
    if (factory == nullptr) return false;
    gst_object_unref(factory);
    return true;
}

void set(GstElement *element, const char *property, const char *value) {
    if (g_object_class_find_property(G_OBJECT_GET_CLASS(element), property) == nullptr) return;
    gst_util_set_object_arg(G_OBJECT(element), property, value);
}

void set(GstElement *element, const char *property, int value) { set(element, property, std::to_string(value).c_str()); }

bool mutableWhilePlaying(GstElement *element, const char *property) {
    const GParamSpec *spec = g_object_class_find_property(G_OBJECT_GET_CLASS(element), property);
    return spec != nullptr && (spec->flags & GST_PARAM_MUTABLE_PLAYING) != 0;
}

std::string takeError(GstBus *bus) {
    GstMessage *message = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR);
    if (message == nullptr) return {};
    GError *error = nullptr;
    gst_message_parse_error(message, &error, nullptr);
    std::string text = std::string(GST_OBJECT_NAME(message->src)) + "：" + (error != nullptr ? error->message : "未知错误");
    g_clear_error(&error);
    gst_message_unref(message);
    return text;
}

}  // namespace gorc::gst
