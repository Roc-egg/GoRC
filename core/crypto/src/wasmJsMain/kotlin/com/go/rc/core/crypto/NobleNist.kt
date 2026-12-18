@file:JsModule("@noble/curves/nist.js")

package com.go.rc.core.crypto

// @noble/curves/nist.js 导出的 p256：P-256（SPAKE2+ 的点运算）。只放外部声明（@file:JsModule 作用于整个文件），调用见 PlatformCrypto.wasmJs.kt。
internal external val p256: JsAny
