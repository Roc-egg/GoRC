#include "platform/android/screen_capture_jni.hpp"

#include <android/native_window_jni.h>

#include "gorc/engine.h"

namespace gorc::platform {
namespace {

constexpr const char *kCaptureClass = "com/go/rc/core/engine/AndroidScreenCapture";
constexpr int kGeometryInts = 4;

JavaVM *javaVm = nullptr;
jclass captureClass = nullptr;  // 全局引用，进程内常驻

struct Methods {
    jmethodID state = nullptr;
    jmethodID geometry = nullptr;
    jmethodID attach = nullptr;
    jmethodID detach = nullptr;
} methods;

// 采集线程是引擎自己建的：首次用到 Java 时附加，线程退出时自动分离（Android 要求必须分离）。
struct ThreadAttachment {
    bool attached = false;
    ~ThreadAttachment() {
        if (attached && javaVm != nullptr) javaVm->DetachCurrentThread();
    }
};

JNIEnv *currentEnv() {
    if (javaVm == nullptr || captureClass == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    const jint status = javaVm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_OK) return env;
    if (status != JNI_EDETACHED) return nullptr;
    thread_local ThreadAttachment attachment;
    if (javaVm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
    attachment.attached = true;
    return env;
}

/** Java 异常不能留到引擎线程上，否则后续任何 JNI 调用都是未定义行为。 */
bool failed(JNIEnv *env) {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionClear();
    return true;
}

}  // namespace

bool registerAndroidScreenCapture(JNIEnv *env) {
    if (env->GetJavaVM(&javaVm) != JNI_OK) return false;
    jclass local = env->FindClass(kCaptureClass);
    if (local == nullptr) return false;
    captureClass = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    methods.state = env->GetStaticMethodID(captureClass, "state", "(Z)I");
    methods.geometry = env->GetStaticMethodID(captureClass, "geometry", "([I)Z");
    methods.attach = env->GetStaticMethodID(captureClass, "attach", "(Landroid/view/Surface;II)Z");
    methods.detach = env->GetStaticMethodID(captureClass, "detach", "()V");
    return methods.state != nullptr && methods.geometry != nullptr && methods.attach != nullptr && methods.detach != nullptr;
}

int screenCaptureState(bool request) {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return GORC_ERR_NOT_SUPPORTED;
    const jint state = env->CallStaticIntMethod(captureClass, methods.state, static_cast<jboolean>(request));
    if (failed(env)) return GORC_ERR_INTERNAL;
    return state < 0 ? GORC_ERR_NOT_SUPPORTED : state;
}

bool readScreenGeometry(ScreenGeometry &out) {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return false;
    jintArray values = env->NewIntArray(kGeometryInts);
    if (values == nullptr) {
        failed(env);
        return false;
    }
    const jboolean ok = env->CallStaticBooleanMethod(captureClass, methods.geometry, values);
    jint ints[kGeometryInts] = {};
    const bool success = !failed(env) && ok == JNI_TRUE;
    if (success) env->GetIntArrayRegion(values, 0, kGeometryInts, ints);
    env->DeleteLocalRef(values);
    if (!success || ints[0] <= 0 || ints[1] <= 0) return false;
    out.width = ints[0];
    out.height = ints[1];
    out.refreshRate = ints[2];
    out.scalePercent = ints[3];
    return true;
}

bool attachCaptureSurface(ANativeWindow *window, int width, int height) {
    JNIEnv *env = currentEnv();
    if (env == nullptr || window == nullptr) return false;
    jobject surface = ANativeWindow_toSurface(env, window);
    if (surface == nullptr) {
        failed(env);
        return false;
    }
    const jboolean ok = env->CallStaticBooleanMethod(captureClass, methods.attach, surface, width, height);
    const bool success = !failed(env) && ok == JNI_TRUE;
    env->DeleteLocalRef(surface);
    return success;
}

void detachCaptureSurface() {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return;
    env->CallStaticVoidMethod(captureClass, methods.detach);
    failed(env);
}

}  // namespace gorc::platform
