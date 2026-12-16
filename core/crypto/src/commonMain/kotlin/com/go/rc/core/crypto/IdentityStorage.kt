package com.go.rc.core.crypto

/** 设备身份私钥（Ed25519 种子）在平台安全存储中的条目名；“重置设备身份”即删除它（docs/03 §4.1）。 */
const val IDENTITY_SECRET_NAME: String = "identity.ed25519"

/** Ed25519 私钥种子长度（RFC 8032）。 */
const val ED25519_SEED_SIZE: Int = 32
