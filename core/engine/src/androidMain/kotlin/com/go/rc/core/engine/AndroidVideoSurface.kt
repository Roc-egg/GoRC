package com.go.rc.core.engine

import android.view.Surface

/**
 * Android 远程画面的渲染目标（docs/02 §3.1）：画面组件 SurfaceView 的 [Surface] 换成 ANativeWindow 指针，
 * 交给 `RtcPeer.setVideoRenderTarget`，引擎把解码后的画面直接输出进去，视频帧不经过 Kotlin（ADR-003）。
 * 方法由引擎的 JNI_OnLoad 注册（native/engine/src/platform/android/native_window_jni.cpp）。
 */
object AndroidVideoSurface {
    /** 返回 +1 引用的 ANativeWindow；Surface 已失效时返回 0。引擎会自己再持有一份，交出去以后就可以 [release]。 */
    @JvmStatic external fun acquire(surface: Surface): Long

    @JvmStatic external fun release(window: Long)
}
