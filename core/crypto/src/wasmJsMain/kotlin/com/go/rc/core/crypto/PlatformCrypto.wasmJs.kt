package com.go.rc.core.crypto

/**
 * Web 端的握手原语尚未接入：后续用 WebCrypto（HKDF、HMAC、AES-GCM）与 @noble（P-256 用 `@noble/curves/p256`、
 * Argon2id 用 `@noble/hashes/argon2`）实现（docs/03 §3）。在那之前 Web 只能显示界面，不能发起加密会话。
 */
actual fun platformCryptoProvider(): CryptoProvider = throw UnsupportedOperationException("Web 端的握手原语尚未实现（后续接入 WebCrypto 与 @noble）")
