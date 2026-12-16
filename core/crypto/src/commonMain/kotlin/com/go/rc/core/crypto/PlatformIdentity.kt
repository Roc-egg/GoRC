package com.go.rc.core.crypto

import com.go.rc.core.storage.SecretStore

/**
 * 当前平台的设备身份（docs/03 §4.1）：首次使用时生成 Ed25519 密钥对，私钥只存在 [secrets]（平台安全存储）里。
 *
 * 原生平台经原生引擎（OpenSSL）生成与签名；Web 用 `@noble/curves`。
 */
expect fun platformIdentityKeyStore(secrets: SecretStore): IdentityKeyStore
