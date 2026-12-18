// Android 画面组件 Surface → ANativeWindow 的 JNI 方法（native_window_jni.cpp）。
#pragma once

#include <jni.h>

namespace gorc::platform {

/** 注册 com.go.rc.core.engine.AndroidVideoSurface 的原生方法；类不存在或注册失败返回 false。 */
bool registerAndroidSurfaceNatives(JNIEnv *env);

}  // namespace gorc::platform
