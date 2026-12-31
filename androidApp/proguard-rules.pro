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

# 屏幕采集桥（native/engine/src/platform/android/screen_capture_jni.cpp）：JNI_OnLoad 按类名查找，方法由采集线程按名字回调。
-keep class com.go.rc.core.engine.AndroidScreenCapture { *; }

# 声音采集桥（native/engine/src/platform/android/audio_android.cpp）：按类名查找，方法按名字回调，feed 按名字注册。
-keep class com.go.rc.core.engine.AndroidAudioCapture { *; }

# 局域网直连的 Ktor 服务端（core:signal 的 LanSignalServer）：调试器探测用到桌面 JVM 的 java.lang.management，Android 上没有，
# Ktor 自己会捕获并当作“没有调试器”。
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
