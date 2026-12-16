// 桌面 macOS：经 JAWT 把原生 CALayer 挂进 AWT 窗口（Kotlin：com.go.rc.core.engine.EngineJawt），远程画面渲染到这里。
#pragma once

#include <jni.h>

namespace gorc::platform {

/** 注册 EngineJawt 的原生方法；类不存在（未打包桌面绑定）时跳过并返回 true。 */
bool registerJawtNatives(JNIEnv *env);

}  // namespace gorc::platform
