// 桌面 Windows 的远程画面渲染目标（docs/02 §3.4）：Compose Desktop 用 SwingPanel 承载一个 AWT 重量级 Canvas，
// 它在 Windows 上有自己的子窗口 HWND。这里经 JAWT 取出 HWND 交给 Kotlin，视频接收器直接在它上面建交换链
// （video_renderer_windows.cpp）；窗口的位置、大小、显隐都由 AWT 管，图层位置不需要另外同步。
//
// jawt.dll 不在链接期依赖：先找进程里已加载的模块，找不到再按 Kotlin 传入的路径（java.home\bin\jawt.dll）加载。
#include "platform/jawt_bridge.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <jawt_md.h>

#include <cstdint>
#include <string>

#include "platform/windows/borderless_window.hpp"
#include "util/log.hpp"

namespace gorc::platform {
namespace {

constexpr const char *kTag = "jawt";
constexpr const char *kJawtClass = "com/go/rc/core/engine/EngineJawt";

using GetAwtFunction = jboolean(JNICALL *)(JNIEnv *, JAWT *);

std::wstring toWide(JNIEnv *env, jstring text) {
    if (text == nullptr) return {};
    const jsize length = env->GetStringLength(text);
    const jchar *chars = env->GetStringChars(text, nullptr);
    if (chars == nullptr) return {};
    std::wstring result(reinterpret_cast<const wchar_t *>(chars), static_cast<size_t>(length));
    env->ReleaseStringChars(text, chars);
    return result;
}

GetAwtFunction findGetAwt(const std::wstring &libraryPath) {
    HMODULE module = GetModuleHandleW(L"jawt.dll");
    if (module == nullptr && !libraryPath.empty()) module = LoadLibraryW(libraryPath.c_str());
    if (module == nullptr) return nullptr;
    return reinterpret_cast<GetAwtFunction>(reinterpret_cast<void *>(GetProcAddress(module, "JAWT_GetAWT")));
}

// 返回组件的 HWND；失败返回 0。必须在 AWT 事件线程上调用，组件需已 addNotify。
jlong attachLayer(JNIEnv *env, jclass, jobject component, jstring jawtLibrary) {
    GetAwtFunction getAwt = findGetAwt(toWide(env, jawtLibrary));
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
    HWND window = nullptr;
    const jint lock = surface->Lock(surface);
    if ((lock & JAWT_LOCK_ERROR) == 0) {
        JAWT_DrawingSurfaceInfo *info = surface->GetDrawingSurfaceInfo(surface);
        if (info != nullptr) {
            const auto *platform = static_cast<const JAWT_Win32DrawingSurfaceInfo *>(info->platformInfo);
            if (platform != nullptr) window = platform->hwnd;
            surface->FreeDrawingSurfaceInfo(info);
        }
        surface->Unlock(surface);
    }
    awt.FreeDrawingSurface(surface);
    if (window == nullptr) {
        log::warn(kTag, "取不到画面窗口句柄");
        return 0;
    }
    log::info(kTag, "远程画面窗口已就绪");
    return static_cast<jlong>(reinterpret_cast<intptr_t>(window));
}

// Windows 上画面直接画在组件自己的 HWND 里，位置与显隐由 AWT 负责，不需要另外同步。
void setLayerBounds(JNIEnv *, jclass, jlong, jint, jint, jint, jint, jboolean) {}

// HWND 归 AWT 所有，引擎不持有引用；渲染器在 Kotlin 清空渲染目标时已释放交换链。
void detachLayer(JNIEnv *, jclass, jlong) {}

jboolean setBorderlessFullscreen(JNIEnv *, jclass, jlong window, jboolean fullscreen) {
    const bool done = windows::setBorderlessFullscreen(reinterpret_cast<HWND>(static_cast<intptr_t>(window)), fullscreen == JNI_TRUE);
    if (!done) log::warn(kTag, "无法进出全屏，错误码 " + std::to_string(GetLastError()));
    return done ? JNI_TRUE : JNI_FALSE;
}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("attachLayer"), const_cast<char *>("(Ljava/awt/Component;Ljava/lang/String;)J"),
     reinterpret_cast<void *>(attachLayer)},
    {const_cast<char *>("setLayerBounds"), const_cast<char *>("(JIIIIZ)V"), reinterpret_cast<void *>(setLayerBounds)},
    {const_cast<char *>("detachLayer"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(detachLayer)},
    {const_cast<char *>("setBorderlessFullscreen"), const_cast<char *>("(JZ)Z"), reinterpret_cast<void *>(setBorderlessFullscreen)},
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
