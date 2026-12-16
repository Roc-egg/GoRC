package com.go.rc.core.crypto

import com.go.rc.core.storage.SecretStore

// B2 进行中：由主线程实现（@noble/curves + 安全存储）。
actual fun platformIdentityKeyStore(secrets: SecretStore): IdentityKeyStore = throw UnsupportedOperationException("B2：Web 版设备身份尚未实现")
