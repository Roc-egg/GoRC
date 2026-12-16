package com.go.rc.core.crypto

/**
 * 当前平台的密码学原语（docs/03 §3）：原生平台经原生引擎（OpenSSL 3.5），Web 用 WebCrypto 与 @noble。
 *
 * @throws UnsupportedOperationException 当前平台还没有实现（Web 端在接入 @noble 前），或原生引擎不可用。
 */
expect fun platformCryptoProvider(): CryptoProvider
