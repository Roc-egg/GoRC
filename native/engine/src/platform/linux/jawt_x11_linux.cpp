// 桌面 Linux 的远程画面渲染目标（docs/02 §3.4、ADR-036）：Compose Desktop 用 SwingPanel 承载一个 AWT 重量级 Canvas，
// 它有自己的 X11 子窗口（Wayland 会话里 AWT 运行在 XWayland 上，也一样）。这里经 JAWT 取出窗口编号交给 Kotlin，
// 视频接收器直接画进去；位置、大小、显隐都由 AWT 管。
//
// libjawt 不在链接期依赖：按 Kotlin 传入的路径（java.home/lib/libjawt.so）加载。
#include "platform/jawt_bridge.hpp"

#include <dlfcn.h>
#include <jawt_md.h>

#include <string>

#include "util/log.hpp"

namespace gorc::platform {
namespace {

constexpr const char *kTag = "jawt";
constexpr const char *kJawtClass = "com/go/rc/core/engine/EngineJawt";

using GetAwtFunction = jboolean(JNICALL *)(JNIEnv *, JAWT *);

GetAwtFunction findGetAwt(JNIEnv *env, jstring path) {
    auto function = reinterpret_cast<GetAwtFunction>(dlsym(RTLD_DEFAULT, "JAWT_GetAWT"));
    if (function != nullptr || path == nullptr) return function;
    const char *text = env->GetStringUTFChars(path, nullptr);
    if (text == nullptr) return nullptr;
    void *library = dlopen(text, RTLD_NOW | RTLD_GLOBAL);
    env->ReleaseStringUTFChars(path, text);
    return library != nullptr ? reinterpret_cast<GetAwtFunction>(dlsym(library, "JAWT_GetAWT")) : nullptr;
}

// 返回组件的 X11 窗口编号；失败返回 0。必须在 AWT 事件线程上调用，组件需已 addNotify。
jlong attachLayer(JNIEnv *env, jclass, jobject component, jstring jawtLibrary) {
    GetAwtFunction getAwt = findGetAwt(env, jawtLibrary);
    if (getAwt == nullptr) {
        log::warn(kTag, "找不到 JAWT_GetAWT");
        return 0;
    }
    JAWT awt{};
    awt.version = JAWT_VERSION_1_4;
    if (getAwt(env, &awt) == JNI_FALSE) {
        log::warn(kTag, "JAWT 初始化失败");
        return 0;
    }
    JAWT_DrawingSurface *surface = awt.GetDrawingSurface(env, component);
    if (surface == nullptr) {
        log::warn(kTag, "组件还没有原生窗口（未 addNotify）");
        return 0;
    }
    jlong window = 0;
    const jint lock = surface->Lock(surface);
    if ((lock & JAWT_LOCK_ERROR) == 0) {
        JAWT_DrawingSurfaceInfo *info = surface->GetDrawingSurfaceInfo(surface);
        if (info != nullptr) {
            const auto *platform = static_cast<const JAWT_X11DrawingSurfaceInfo *>(info->platformInfo);
            if (platform != nullptr) window = static_cast<jlong>(platform->drawable);
            surface->FreeDrawingSurfaceInfo(info);
        }
        surface->Unlock(surface);
    }
    awt.FreeDrawingSurface(surface);
    if (window == 0) log::warn(kTag, "取不到画面窗口");
    else log::info(kTag, "远程画面窗口已就绪");
    return window;
}

// 画面直接画在组件自己的窗口里，不需要另外同步位置。
void setLayerBounds(JNIEnv *, jclass, jlong, jint, jint, jint, jint, jboolean) {}

// 窗口归 AWT 所有；渲染器在 Kotlin 清空渲染目标时已不再使用它。
void detachLayer(JNIEnv *, jclass, jlong) {}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("attachLayer"), const_cast<char *>("(Ljava/awt/Component;Ljava/lang/String;)J"),
     reinterpret_cast<void *>(attachLayer)},
    {const_cast<char *>("setLayerBounds"), const_cast<char *>("(JIIIIZ)V"), reinterpret_cast<void *>(setLayerBounds)},
    {const_cast<char *>("detachLayer"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(detachLayer)},
};

}  // namespace

bool registerJawtNatives(JNIEnv *env) {
    jclass bridge = env->FindClass(kJawtClass);
    if (bridge == nullptr) {
        env->ExceptionClear();
        return true;
    }
    const bool registered =
        env->RegisterNatives(bridge, kMethods, static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]))) == JNI_OK;
    env->DeleteLocalRef(bridge);
    return registered;
}

}  // namespace gorc::platform
