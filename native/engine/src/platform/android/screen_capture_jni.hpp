// Android 屏幕采集的 Java 桥（docs/02 §3.1、ADR-026）：系统只在 Java 层提供 MediaProjection / VirtualDisplay，
// 引擎建好编码器的输入 Surface 后交给 Kotlin 的 AndroidScreenCapture 挂到虚拟显示器上，视频帧不经过 Java。
#pragma once

#include <android/native_window.h>
#include <jni.h>

namespace gorc::platform {

/** 屏幕当前方向下的像素尺寸与刷新率。 */
struct ScreenGeometry {
    int width = 0;
    int height = 0;
    int refreshRate = 0;
    int scalePercent = 100;
};

/** JNI_OnLoad 时查好类与方法：引擎自己的线程上 FindClass 找不到应用的类。 */
bool registerAndroidScreenCapture(JNIEnv *env);

/** 1 正在共享屏幕、0 没有；宿主没有提供采集能力时为 GORC_ERR_NOT_SUPPORTED。request 且没有时弹出系统授权。 */
int screenCaptureState(bool request);

/** 读取屏幕尺寸；没有在共享时返回 false。 */
bool readScreenGeometry(ScreenGeometry &out);

/** 把虚拟显示器的输出改为 window（尺寸 width×height）；共享已停止等失败返回 false。 */
bool attachCaptureSurface(ANativeWindow *window, int width, int height);

/** 摘下输出：返回后虚拟显示器不再往编码器的 Surface 写，编码器可以释放。 */
void detachCaptureSurface();

}  // namespace gorc::platform
