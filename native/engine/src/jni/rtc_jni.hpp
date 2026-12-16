// 对端连接与视频的 JNI 绑定（Kotlin：com.go.rc.core.engine.EngineRtcJni），由 engine_jni.cpp 的 JNI_OnLoad 调用注册。
#pragma once

#include <jni.h>

namespace gorc::jni {

/** 注册 EngineRtcJni 的原生方法（桌面 macOS 还有 EngineJawt）；失败时返回 false，JNI_OnLoad 随之失败。 */
bool registerRtcNatives(JNIEnv *env);

}  // namespace gorc::jni
