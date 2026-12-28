// 桌面 macOS 的远程画面图层（docs/02 §3.4）：Compose Desktop 用 SwingPanel 承载一个 AWT 重量级 Canvas，
// 这里经 JAWT 取得该窗口的根图层（JAWT_SurfaceLayers.windowLayer），在其中加一个宿主 CALayer，
// 位置由 Kotlin 按组件在根面板中的位置下发；引擎的视频接收器再在宿主图层里加 AVSampleBufferDisplayLayer。
//
// 与 Compose 自己（Skiko）挂 Metal 图层的方式相同：直接加到 windowLayer，而不是设置 JAWT_SurfaceLayers.layer——
// 后者的位置由 AWT 按窗口坐标（含标题栏）计算，与根图层的坐标系对不上。
//
// libjawt 不在链接期依赖：桌面 JVM 的库路径因发行版而异，运行时用 dlsym 找 JAWT_GetAWT，找不到再按
// Kotlin 传入的路径（java.home/lib/libjawt.dylib）dlopen。图层操作全部在主线程上异步执行（AppKit 要求）。
#include "platform/jawt_bridge.hpp"

#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#include <dlfcn.h>
#include <jawt_md.h>

#include <string>

#include "platform/apple/full_screen_macos.hpp"
#include "platform/apple/input_method_macos.hpp"
#include "util/log.hpp"

namespace gorc::platform {
namespace {

constexpr const char *kTag = "jawt";
constexpr const char *kJawtClass = "com/go/rc/core/engine/EngineJawt";

using GetAwtFunction = jboolean(JNICALL *)(JNIEnv *, JAWT *);

GetAwtFunction findGetAwt(const std::string &libraryPath) {
    auto function = reinterpret_cast<GetAwtFunction>(dlsym(RTLD_DEFAULT, "JAWT_GetAWT"));
    if (function == nullptr && !libraryPath.empty()) {
        void *library = dlopen(libraryPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (library != nullptr) function = reinterpret_cast<GetAwtFunction>(dlsym(library, "JAWT_GetAWT"));
    }
    return function;
}

std::string toUtf8(JNIEnv *env, jstring text) {
    if (text == nullptr) return {};
    const char *chars = env->GetStringUTFChars(text, nullptr);
    std::string result = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(text, chars);
    return result;
}

CALayer *layerFromHandle(jlong handle) { return (__bridge CALayer *)reinterpret_cast<void *>(static_cast<intptr_t>(handle)); }

// 返回 +1 引用的宿主 CALayer 指针（detachLayer 释放）；失败返回 0。必须在 AWT 事件线程上调用，组件需已 addNotify。
jlong attachLayer(JNIEnv *env, jclass, jobject component, jstring jawtLibrary) {
    @autoreleasepool {
        GetAwtFunction getAwt = findGetAwt(toUtf8(env, jawtLibrary));
        if (getAwt == nullptr) {
            log::warn(kTag, "找不到 JAWT_GetAWT");
            return 0;
        }
        JAWT awt;
        awt.version = JAWT_VERSION_1_4 | JAWT_MACOSX_USE_CALAYER;
        if (getAwt(env, &awt) == JNI_FALSE) {
            log::warn(kTag, "JAWT 初始化失败");
            return 0;
        }
        JAWT_DrawingSurface *surface = awt.GetDrawingSurface(env, component);
        if (surface == nullptr) {
            log::warn(kTag, "组件还没有原生窗口（未 addNotify）");
            return 0;
        }
        CALayer *windowLayer = nil;
        const jint lock = surface->Lock(surface);
        if ((lock & JAWT_LOCK_ERROR) == 0) {
            JAWT_DrawingSurfaceInfo *info = surface->GetDrawingSurfaceInfo(surface);
            if (info != nullptr) {
                id<JAWT_SurfaceLayers> surfaceLayers = (__bridge id<JAWT_SurfaceLayers>)info->platformInfo;
                windowLayer = surfaceLayers.windowLayer;
                surface->FreeDrawingSurfaceInfo(info);
            }
            surface->Unlock(surface);
        }
        awt.FreeDrawingSurface(surface);
        if (windowLayer == nil) {
            log::warn(kTag, "取不到窗口根图层");
            return 0;
        }
        // 对象在当前线程创建、属性在主线程设置：没有 run loop 的线程上改图层属性需要显式事务。
        CALayer *host = [[CALayer alloc] init];
        dispatch_async(dispatch_get_main_queue(), ^{
          [CATransaction begin];
          [CATransaction setDisableActions:YES];
          host.backgroundColor = CGColorGetConstantColor(kCGColorBlack);
          host.frame = CGRectZero;
          [windowLayer addSublayer:host];
          [CATransaction commit];
        });
        log::info(kTag, "远程画面图层已挂到窗口");
        return static_cast<jlong>(reinterpret_cast<intptr_t>(CFBridgingRetain(host)));
    }
}

// x、y 为组件在根面板中的位置（左上角原点，单位为点），由这里换算到根图层的左下角原点坐标。
void setLayerBounds(JNIEnv *, jclass, jlong handle, jint x, jint y, jint width, jint height, jboolean visible) {
    if (handle == 0) return;
    CALayer *host = layerFromHandle(handle);
    dispatch_async(dispatch_get_main_queue(), ^{
      CALayer *parent = host.superlayer;
      if (parent == nil) return;
      const CGFloat flippedY = parent.geometryFlipped ? y : parent.bounds.size.height - y - height;
      [CATransaction begin];
      [CATransaction setDisableActions:YES];
      host.frame = CGRectMake(x, flippedY, width, height);
      host.hidden = visible ? NO : YES;
      [CATransaction commit];
      if (log::enabled(log::Level::Debug)) {
          log::debug(kTag, "画面图层位置 (" + std::to_string(x) + ", " + std::to_string(static_cast<int>(flippedY)) + ") " +
                               std::to_string(width) + "×" + std::to_string(height) + "，根图层高 " +
                               std::to_string(static_cast<int>(parent.bounds.size.height)) + (visible ? "" : "，隐藏"));
      }
    });
}

void detachLayer(JNIEnv *, jclass, jlong handle) {
    if (handle == 0) return;
    CALayer *host = CFBridgingRelease(reinterpret_cast<void *>(static_cast<intptr_t>(handle)));
    dispatch_async(dispatch_get_main_queue(), ^{
      [CATransaction begin];
      [CATransaction setDisableActions:YES];
      [host removeFromSuperlayer];
      [CATransaction commit];
    });
}

void hideMenuBarInFullscreen(JNIEnv *, jclass, jboolean hidden) { apple::hideMenuBarInFullScreen(hidden == JNI_TRUE); }

jboolean isFullscreen(JNIEnv *, jclass) { return apple::isFullScreen() ? JNI_TRUE : JNI_FALSE; }

void bypassInputMethod(JNIEnv *, jclass, jboolean bypassed) { apple::bypassInputMethod(bypassed == JNI_TRUE); }

void stickToTopOf(JNIEnv *, jclass, jlong window, jlong owner) {
    apple::stickToTopOf(reinterpret_cast<void *>(window), reinterpret_cast<void *>(owner));
}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("attachLayer"), const_cast<char *>("(Ljava/awt/Component;Ljava/lang/String;)J"),
     reinterpret_cast<void *>(attachLayer)},
    {const_cast<char *>("setLayerBounds"), const_cast<char *>("(JIIIIZ)V"), reinterpret_cast<void *>(setLayerBounds)},
    {const_cast<char *>("detachLayer"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(detachLayer)},
    {const_cast<char *>("hideMenuBarInFullscreen"), const_cast<char *>("(Z)V"), reinterpret_cast<void *>(hideMenuBarInFullscreen)},
    {const_cast<char *>("isFullscreen"), const_cast<char *>("()Z"), reinterpret_cast<void *>(isFullscreen)},
    {const_cast<char *>("bypassInputMethod"), const_cast<char *>("(Z)V"), reinterpret_cast<void *>(bypassInputMethod)},
    {const_cast<char *>("stickToTopOf"), const_cast<char *>("(JJ)V"), reinterpret_cast<void *>(stickToTopOf)},
};

}  // namespace

bool registerJawtNatives(JNIEnv *env) {
    jclass bridge = env->FindClass(kJawtClass);
    if (bridge == nullptr) {
        env->ExceptionClear();
        return true;
    }
    const bool registered = env->RegisterNatives(bridge, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) == JNI_OK;
    env->DeleteLocalRef(bridge);
    return registered;
}

}  // namespace gorc::platform
