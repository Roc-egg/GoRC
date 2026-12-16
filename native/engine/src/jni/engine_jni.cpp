// JNI 绑定（Android 与桌面 JVM 共用），对应 Kotlin 的 com.go.rc.core.engine.EngineJni。
//
// 用 RegisterNatives 显式注册而不是依赖 Java_包名_类名_方法名 的符号约定：符号表里只需要导出 JNI_OnLoad，
// Kotlin 侧改名时也会在加载时立刻失败，而不是等到第一次调用。
#include <jni.h>

#include <algorithm>
#include <cstring>
#include <string>
#include <vector>

#include "gorc/engine.h"
#include "jni/crypto_jni.hpp"
#include "jni/rtc_jni.hpp"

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

// ---- 密码学原语（gorc_random、gorc_sha256、gorc_ed25519_*）----
// 入参拷进引擎自己的缓冲区再调用 C API；种子用完立即清零，不让机密在 JNI 缓冲区里多停留。

std::vector<uint8_t> copyIn(JNIEnv *env, jbyteArray array) {
    const jsize length = env->GetArrayLength(array);
    std::vector<uint8_t> bytes(static_cast<size_t>(length));
    if (length > 0) env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte *>(bytes.data()));
    return bytes;
}

void copyOut(JNIEnv *env, jbyteArray array, const uint8_t *bytes, size_t length) {
    env->SetByteArrayRegion(array, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(bytes));
}

void wipe(std::vector<uint8_t> &bytes) { std::fill(bytes.begin(), bytes.end(), uint8_t{0}); }

bool hasLength(JNIEnv *env, jbyteArray array, size_t length) {
    return array != nullptr && static_cast<size_t>(env->GetArrayLength(array)) == length;
}

jint random(JNIEnv *env, jclass, jbyteArray out) {
    std::vector<uint8_t> bytes(static_cast<size_t>(env->GetArrayLength(out)));
    const int result = gorc_random(bytes.data(), bytes.size());
    if (result == GORC_OK) copyOut(env, out, bytes.data(), bytes.size());
    wipe(bytes);
    return result;
}

jint sha256(JNIEnv *env, jclass, jbyteArray data, jbyteArray out) {
    if (!hasLength(env, out, GORC_SHA256_LENGTH)) return GORC_ERR_INVALID_ARGUMENT;
    const std::vector<uint8_t> input = copyIn(env, data);
    uint8_t digest[GORC_SHA256_LENGTH];
    const int result = gorc_sha256(input.data(), input.size(), digest);
    if (result == GORC_OK) copyOut(env, out, digest, sizeof(digest));
    return result;
}

jint ed25519Generate(JNIEnv *env, jclass, jbyteArray seedOut, jbyteArray publicKeyOut) {
    if (!hasLength(env, seedOut, GORC_ED25519_SEED_LENGTH) || !hasLength(env, publicKeyOut, GORC_ED25519_PUBLIC_KEY_LENGTH)) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<uint8_t> seed(GORC_ED25519_SEED_LENGTH);
    uint8_t publicKey[GORC_ED25519_PUBLIC_KEY_LENGTH];
    const int result = gorc_ed25519_generate(seed.data(), publicKey);
    if (result == GORC_OK) {
        copyOut(env, seedOut, seed.data(), seed.size());
        copyOut(env, publicKeyOut, publicKey, sizeof(publicKey));
    }
    wipe(seed);
    return result;
}

jint ed25519PublicKey(JNIEnv *env, jclass, jbyteArray seedArray, jbyteArray publicKeyOut) {
    if (!hasLength(env, seedArray, GORC_ED25519_SEED_LENGTH) || !hasLength(env, publicKeyOut, GORC_ED25519_PUBLIC_KEY_LENGTH)) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<uint8_t> seed = copyIn(env, seedArray);
    uint8_t publicKey[GORC_ED25519_PUBLIC_KEY_LENGTH];
    const int result = gorc_ed25519_public_key(seed.data(), publicKey);
    wipe(seed);
    if (result == GORC_OK) copyOut(env, publicKeyOut, publicKey, sizeof(publicKey));
    return result;
}

jint ed25519Sign(JNIEnv *env, jclass, jbyteArray seedArray, jbyteArray messageArray, jbyteArray signatureOut) {
    if (!hasLength(env, seedArray, GORC_ED25519_SEED_LENGTH) || !hasLength(env, signatureOut, GORC_ED25519_SIGNATURE_LENGTH)) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<uint8_t> seed = copyIn(env, seedArray);
    const std::vector<uint8_t> message = copyIn(env, messageArray);
    uint8_t signature[GORC_ED25519_SIGNATURE_LENGTH];
    const int result = gorc_ed25519_sign(seed.data(), message.data(), message.size(), signature);
    wipe(seed);
    if (result == GORC_OK) copyOut(env, signatureOut, signature, sizeof(signature));
    return result;
}

jint ed25519Verify(JNIEnv *env, jclass, jbyteArray publicKeyArray, jbyteArray messageArray, jbyteArray signatureArray) {
    if (!hasLength(env, publicKeyArray, GORC_ED25519_PUBLIC_KEY_LENGTH) ||
        !hasLength(env, signatureArray, GORC_ED25519_SIGNATURE_LENGTH)) {
        return 0;
    }
    const std::vector<uint8_t> publicKey = copyIn(env, publicKeyArray);
    const std::vector<uint8_t> message = copyIn(env, messageArray);
    const std::vector<uint8_t> signature = copyIn(env, signatureArray);
    return gorc_ed25519_verify(publicKey.data(), message.data(), message.size(), signature.data());
}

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
    {const_cast<char *>("random"), const_cast<char *>("([B)I"), reinterpret_cast<void *>(random)},
    {const_cast<char *>("sha256"), const_cast<char *>("([B[B)I"), reinterpret_cast<void *>(sha256)},
    {const_cast<char *>("ed25519Generate"), const_cast<char *>("([B[B)I"), reinterpret_cast<void *>(ed25519Generate)},
    {const_cast<char *>("ed25519PublicKey"), const_cast<char *>("([B[B)I"), reinterpret_cast<void *>(ed25519PublicKey)},
    {const_cast<char *>("ed25519Sign"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(ed25519Sign)},
    {const_cast<char *>("ed25519Verify"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(ed25519Verify)},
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
    if (gorc::jni::registerCryptoNatives(env) != JNI_OK) return JNI_ERR;
    if (!gorc::jni::registerRtcNatives(env)) return JNI_ERR;
    return JNI_VERSION_1_6;
}
