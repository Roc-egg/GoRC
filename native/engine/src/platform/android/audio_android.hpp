// Android 采集播放的声音只有 Java 接口（AudioPlaybackCapture），由 AndroidAudioCapture 读出来送进引擎。
#pragma once

#include <jni.h>

namespace gorc::platform {

/** 登记 AndroidAudioCapture 的方法，失败时声音采集按不支持处理。 */
bool registerAndroidAudioCapture(JNIEnv *env);

}  // namespace gorc::platform
