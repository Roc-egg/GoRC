// Android 远程画面的渲染目标（docs/02 §3.1）：把画面组件 SurfaceView 的 Surface 换成 ANativeWindow 指针，
// Kotlin 侧作为 RtcPeer.setVideoRenderTarget 的参数交给解码器。只有 Android 的引擎注册这组方法。
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include "platform/android/native_window_jni.hpp"

namespace gorc::platform {
namespace {

constexpr const char *kSurfaceClass = "com/go/rc/core/engine/AndroidVideoSurface";

/** 返回 +1 引用的 ANativeWindow（Surface 已失效时为 0）；调用方用完后 release。 */
jlong acquire(JNIEnv *env, jclass, jobject surface) {
    if (surface == nullptr) return 0;
    return reinterpret_cast<jlong>(ANativeWindow_fromSurface(env, surface));
}

void release(JNIEnv *, jclass, jlong window) {
    if (window != 0) ANativeWindow_release(reinterpret_cast<ANativeWindow *>(window));
}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("acquire"), const_cast<char *>("(Landroid/view/Surface;)J"), reinterpret_cast<void *>(acquire)},
    {const_cast<char *>("release"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(release)},
};

}  // namespace

bool registerAndroidSurfaceNatives(JNIEnv *env) {
    jclass surfaceClass = env->FindClass(kSurfaceClass);
    if (surfaceClass == nullptr) return false;
    const bool registered =
        env->RegisterNatives(surfaceClass, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) == JNI_OK;
    env->DeleteLocalRef(surfaceClass);
    return registered;
}

}  // namespace gorc::platform
