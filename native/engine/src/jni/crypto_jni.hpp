// 端到端加密原语的 JNI 注册入口（crypto_jni.cpp），由 engine_jni.cpp 的 JNI_OnLoad 调用。
#ifndef GORC_JNI_CRYPTO_JNI_HPP
#define GORC_JNI_CRYPTO_JNI_HPP

#include <jni.h>

namespace gorc::jni {

/** 把 E2EE 原语注册到 Kotlin 的 com.go.rc.core.engine.EngineCryptoJni；成功返回 JNI_OK。 */
jint registerCryptoNatives(JNIEnv *env);

}  // namespace gorc::jni

#endif  // GORC_JNI_CRYPTO_JNI_HPP
