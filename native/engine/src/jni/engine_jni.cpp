// JNI 绑定（Android 与桌面 JVM 共用），对应 Kotlin 的 com.go.rc.core.engine.EngineJni。
//
// 用 RegisterNatives 显式注册而不是依赖 Java_包名_类名_方法名 的符号约定：符号表里只需要导出 JNI_OnLoad，
// Kotlin 侧改名时也会在加载时立刻失败，而不是等到第一次调用。
#include <jni.h>

#include <algorithm>
#include <cstring>
#include <string>

#include "gorc/engine.h"

namespace {

constexpr const char *kBridgeClass = "com/go/rc/core/engine/EngineJni";

JavaVM *javaVm = nullptr;
jclass bridgeClass = nullptr;     // 全局引用，进程内常驻
jmethodID onLogMethod = nullptr;  // static void onLog(int level, String tag, byte[] message)

// 引擎线程首次回调 Java 时附加到 JVM，线程退出时由 thread_local 析构自动分离（Android 要求必须分离）。
struct ThreadAttachment {
    bool attached = false;
    ~ThreadAttachment() {
        if (attached && javaVm != nullptr) javaVm->DetachCurrentThread();
    }
};

JNIEnv *currentEnv() {
    if (javaVm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    const jint status = javaVm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_OK) return env;
    if (status != JNI_EDETACHED) return nullptr;
    thread_local ThreadAttachment attachment;
#if defined(__ANDROID__)
    if (javaVm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
#else
    if (javaVm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), nullptr) != JNI_OK) return nullptr;
#endif
    attachment.attached = true;
    return env;
}

void logToJava(int level, const char *tag, const char *message, void * /*user*/) {
    JNIEnv *env = currentEnv();
    if (env == nullptr || bridgeClass == nullptr || onLogMethod == nullptr) return;
    jstring jTag = env->NewStringUTF(tag);
    const auto length = static_cast<jsize>(std::strlen(message));
    jbyteArray jMessage = env->NewByteArray(length);
    if (jTag != nullptr && jMessage != nullptr) {
        env->SetByteArrayRegion(jMessage, 0, length, reinterpret_cast<const jbyte *>(message));
        env->CallStaticVoidMethod(bridgeClass, onLogMethod, static_cast<jint>(level), jTag, jMessage);
    }
    // 日志回调里的 Java 异常不能留到引擎线程上，否则后续任何 JNI 调用都是未定义行为。
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (jTag != nullptr) env->DeleteLocalRef(jTag);
    if (jMessage != nullptr) env->DeleteLocalRef(jMessage);
}

jint apiVersion(JNIEnv *, jclass) { return gorc_engine_api_version(); }

jstring version(JNIEnv *env, jclass) { return env->NewStringUTF(gorc_engine_version()); }

// 成功返回耗时毫秒（≥ 0），失败返回 GORC_ERR_*（< 0），省去在 JNI 里构造结果对象。
jint datachannelLoopback(JNIEnv *, jclass, jint timeoutMs) {
    int elapsed = 0;
    const int result = gorc_diag_datachannel_loopback(timeoutMs, &elapsed);
    return result == GORC_OK ? elapsed : result;
}

void setLogLevel(JNIEnv *, jclass, jint minLevel, jboolean enabled) {
    gorc_set_log_callback(enabled ? logToJava : nullptr, nullptr, minLevel);
}

// 以下为平台安全存储（gorc_secret_*）。名字由 Kotlin 侧校验后传入，这里仍按 C API 的规则再校验一次。
std::string toUtf8(JNIEnv *env, jstring text) {
    const char *chars = env->GetStringUTFChars(text, nullptr);
    std::string result = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(text, chars);
    return result;
}

jint secretSetDirectory(JNIEnv *env, jclass, jstring directory) {
    return gorc_secret_set_directory(toUtf8(env, directory).c_str());
}

jint secretPut(JNIEnv *env, jclass, jstring name, jbyteArray value) {
    const std::string key = toUtf8(env, name);
    const jsize length = env->GetArrayLength(value);
    jbyte *bytes = env->GetByteArrayElements(value, nullptr);
    const int result = gorc_secret_put(key.c_str(), reinterpret_cast<const uint8_t *>(bytes), static_cast<size_t>(length));
    // JNI_ABORT：不回写，且尽快释放可能是副本的缓冲区。
    env->ReleaseByteArrayElements(value, bytes, JNI_ABORT);
    return result;
}

// 返回值放在 status[0]（GORC_OK 或 GORC_ERR_*）；成功时返回内容，否则返回 null。
jbyteArray secretGet(JNIEnv *env, jclass, jstring name, jintArray status) {
    const std::string key = toUtf8(env, name);
    size_t length = 0;
    int result = gorc_secret_get(key.c_str(), nullptr, &length);
    jbyteArray value = nullptr;
    if (result == GORC_ERR_BUFFER_TOO_SMALL) {
        std::string buffer(length, '\0');
        result = gorc_secret_get(key.c_str(), reinterpret_cast<uint8_t *>(buffer.data()), &length);
        if (result == GORC_OK) {
            value = env->NewByteArray(static_cast<jsize>(length));
            if (value != nullptr) {
                env->SetByteArrayRegion(value, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(buffer.data()));
            }
        }
        std::fill(buffer.begin(), buffer.end(), '\0');
    }
    const jint code = result;
    env->SetIntArrayRegion(status, 0, 1, &code);
    return value;
}

jint secretDelete(JNIEnv *env, jclass, jstring name) { return gorc_secret_delete(toUtf8(env, name).c_str()); }

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("apiVersion"), const_cast<char *>("()I"), reinterpret_cast<void *>(apiVersion)},
    {const_cast<char *>("version"), const_cast<char *>("()Ljava/lang/String;"), reinterpret_cast<void *>(version)},
    {const_cast<char *>("datachannelLoopback"), const_cast<char *>("(I)I"),
     reinterpret_cast<void *>(datachannelLoopback)},
    {const_cast<char *>("setLogLevel"), const_cast<char *>("(IZ)V"), reinterpret_cast<void *>(setLogLevel)},
    {const_cast<char *>("secretSetDirectory"), const_cast<char *>("(Ljava/lang/String;)I"),
     reinterpret_cast<void *>(secretSetDirectory)},
    {const_cast<char *>("secretPut"), const_cast<char *>("(Ljava/lang/String;[B)I"), reinterpret_cast<void *>(secretPut)},
    {const_cast<char *>("secretGet"), const_cast<char *>("(Ljava/lang/String;[I)[B"), reinterpret_cast<void *>(secretGet)},
    {const_cast<char *>("secretDelete"), const_cast<char *>("(Ljava/lang/String;)I"), reinterpret_cast<void *>(secretDelete)},
};

}  // namespace

extern "C" GORC_API jint JNI_OnLoad(JavaVM *vm, void *) {
    javaVm = vm;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass local = env->FindClass(kBridgeClass);
    if (local == nullptr) return JNI_ERR;
    bridgeClass = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    onLogMethod = env->GetStaticMethodID(bridgeClass, "onLog", "(ILjava/lang/String;[B)V");
    if (onLogMethod == nullptr) return JNI_ERR;
    if (env->RegisterNatives(bridgeClass, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
