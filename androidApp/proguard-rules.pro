# 原生引擎 JNI 桥：JNI_OnLoad 按类名 com/go/rc/core/engine/EngineJni 注册原生方法并回调 onLog，
# 类名、方法名、签名都不能被混淆或移除（native/engine/src/jni/engine_jni.cpp）。
-keep class com.go.rc.core.engine.EngineJni { *; }
# 握手原语的 JNI 桥：JNI_OnLoad 按类名 com/go/rc/core/engine/EngineCryptoJni 注册（native/engine/src/jni/crypto_jni.cpp）。
-keep class com.go.rc.core.engine.EngineCryptoJni { *; }
