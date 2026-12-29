// Linux 平台层用到的 GStreamer 公共工具（ADR-036）：初始化、引用管理、可有可无的属性。
#pragma once

#include <gst/gst.h>

#include <memory>
#include <string>

#include "video/video_pipeline.hpp"

namespace gorc::gst {

/** 第一次调用时初始化 GStreamer；失败（缺少库、插件注册表坏了）返回 false，视频接口按“不支持”处理。 */
bool ready();

/** 元件在本机是否可用；硬件编解码插件只在有相应显卡时注册元件。 */
bool available(const char *element);

struct Unref {
    void operator()(GstElement *element) const {
        // 不先回到 NULL 就释放，GStreamer 会报错并泄漏线程与显卡资源。
        gst_element_set_state(element, GST_STATE_NULL);
        gst_object_unref(element);
    }
    void operator()(GstBus *bus) const { gst_object_unref(bus); }
    void operator()(GstCaps *caps) const { gst_caps_unref(caps); }
    void operator()(GstSample *sample) const { gst_sample_unref(sample); }
    void operator()(GstBuffer *buffer) const { gst_buffer_unref(buffer); }
};

/** 独占一条管线（或其中借出的元件之外的对象）；释放时先停到 NULL。 */
using Pipeline = std::unique_ptr<GstElement, Unref>;
using Bus = std::unique_ptr<GstBus, Unref>;
using Caps = std::unique_ptr<GstCaps, Unref>;
using Sample = std::unique_ptr<GstSample, Unref>;
using Buffer = std::unique_ptr<GstBuffer, Unref>;

/** 按文本设置属性；元件没有这个属性时跳过——同一个元件在不同版本里的属性不完全一样。 */
void set(GstElement *element, const char *property, const char *value);
void set(GstElement *element, const char *property, int value);

/** 属性能否在播放中修改（码率）。 */
bool mutableWhilePlaying(GstElement *element, const char *property);

/** 总线上有没有错误；有则返回说明（元件名与信息，不含画面内容）。 */
std::string takeError(GstBus *bus);

/** 元素名对应的编解码方式：va、nv 开头的插件用显卡，其余（x264、openh264、libav）是软件。 */
inline video::CodecInfo describeCodec(const std::string &element) {
    const bool hardware = element.rfind("va", 0) == 0 || element.rfind("nv", 0) == 0;
    return {hardware ? video::CodecKind::Hardware : video::CodecKind::Software, element};
}

}  // namespace gorc::gst
