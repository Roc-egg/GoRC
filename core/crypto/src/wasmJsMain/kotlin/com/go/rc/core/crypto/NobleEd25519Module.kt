@file:JsModule("@noble/curves/ed25519.js")

package com.go.rc.core.crypto

// @noble/curves 的 Ed25519（MIT，经审计；ADR-017）。最低支持的浏览器（Chrome 119 等）没有 WebCrypto Ed25519，
// 因此 Web 端统一用它。本文件只放外部声明：@file:JsModule 作用于整个文件。
internal external val ed25519: NobleEd25519
