package com.go.rc.core.engine

// APK 里的 lib/<abi>/libgorc_engine.so 由 androidApp 打包（tools/native/build.sh android-*），系统按 ABI 选择。
internal actual fun loadEngineLibrary() {
    System.loadLibrary("gorc_engine")
}
