@file:JsModule("@noble/ciphers/aes.js")

package com.go.rc.core.crypto

// @noble/ciphers/aes.js 导出的 gcm：AES-GCM。只放外部声明（@file:JsModule 作用于整个文件），调用见 PlatformCrypto.wasmJs.kt。
internal external val gcm: JsAny
