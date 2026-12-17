// 桌面 JVM 的远程画面渲染目标（Kotlin：com.go.rc.core.engine.EngineJawt / DesktopVideoLayer），经 JAWT 取得：
// - macOS（platform/apple/jawt_layer_macos.mm）：在 AWT 窗口根图层里挂一个宿主 CALayer；
// - Windows（platform/windows/jawt_hwnd_windows.cpp）：直接取重量级 Canvas 的 HWND，引擎在其上建交换链。
#pragma once

#include <jni.h>

namespace gorc::platform {

/** 注册 EngineJawt 的原生方法；类不存在（未打包桌面绑定）时跳过并返回 true。 */
bool registerJawtNatives(JNIEnv *env);

}  // namespace gorc::platform
