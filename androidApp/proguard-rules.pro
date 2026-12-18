# 原生引擎 JNI 桥：JNI_OnLoad 按类名 com/go/rc/core/engine/EngineJni 注册原生方法并回调 onLog，
# 类名、方法名、签名都不能被混淆或移除（native/engine/src/jni/engine_jni.cpp）。
-keep class com.go.rc.core.engine.EngineJni { *; }
# 握手原语的 JNI 桥：JNI_OnLoad 按类名 com/go/rc/core/engine/EngineCryptoJni 注册（native/engine/src/jni/crypto_jni.cpp）。
-keep class com.go.rc.core.engine.EngineCryptoJni { *; }

# 对端连接与视频的 JNI 桥（native/engine/src/jni/rtc_jni.cpp）：EngineRtcJni 的原生方法按名字注册，
# JniPeerCallbacks 的方法由原生代码按名字与签名回调，二者都不能被混淆或移除。
-keep class com.go.rc.core.engine.EngineRtcJni { *; }
-keep class com.go.rc.core.engine.JniPeerCallbacks { *; }

# 远程画面的 Surface → ANativeWindow（native/engine/src/platform/android/native_window_jni.cpp）：JNI_OnLoad 按类名注册。
-keep class com.go.rc.core.engine.AndroidVideoSurface { *; }
