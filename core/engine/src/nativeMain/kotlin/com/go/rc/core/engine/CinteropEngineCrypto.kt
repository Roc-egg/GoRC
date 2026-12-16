package com.go.rc.core.engine

import com.go.rc.core.engine.cinterop.gorc_aes_gcm_open
import com.go.rc.core.engine.cinterop.gorc_aes_gcm_seal
import com.go.rc.core.engine.cinterop.gorc_argon2id
import com.go.rc.core.engine.cinterop.gorc_hkdf_sha256
import com.go.rc.core.engine.cinterop.gorc_hmac_sha256
import com.go.rc.core.engine.cinterop.gorc_p256_add
import com.go.rc.core.engine.cinterop.gorc_p256_mul
import com.go.rc.core.engine.cinterop.gorc_p256_mul_base
import com.go.rc.core.engine.cinterop.gorc_p256_point_check
import com.go.rc.core.engine.cinterop.gorc_p256_scalar_random
import com.go.rc.core.engine.cinterop.gorc_p256_scalar_reduce
import com.go.rc.core.engine.cinterop.gorc_p256_sub
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned

// iOS 与鸿蒙经 cinterop 直接调用 engine.h 的握手原语（与 JNI 版 JniEngineCrypto 行为一致）。
@OptIn(ExperimentalForeignApi::class)
internal object CinteropEngineCrypto : EngineCrypto {
    override fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val out = ByteArray(HMAC_SHA256_LENGTH)
        key.pin { k ->
            data.pin { d ->
                out.pin { o -> checkEngineResult(gorc_hmac_sha256(k, key.size.convert(), d, data.size.convert(), o), "HMAC-SHA256") }
            }
        }
        return out
    }

    override fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        requireHkdfLength(length)
        val out = ByteArray(length)
        inputKeyMaterial.pin { k ->
            salt.pin { s ->
                info.pin { i ->
                    out.pin { o ->
                        checkEngineResult(
                            gorc_hkdf_sha256(
                                k,
                                inputKeyMaterial.size.convert(),
                                s,
                                salt.size.convert(),
                                i,
                                info.size.convert(),
                                o,
                                length.convert(),
                            ),
                            "HKDF-SHA256",
                        )
                    }
                }
            }
        }
        return out
    }

    override fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        requireGcmArguments(key, nonce)
        val out = ByteArray(plaintext.size + AES_GCM_TAG_LENGTH)
        key.pin { k ->
            nonce.pin { n ->
                plaintext.pin { p ->
                    associatedData.pin { a ->
                        out.pin { o ->
                            checkEngineResult(
                                gorc_aes_gcm_seal(k, n, p, plaintext.size.convert(), a, associatedData.size.convert(), o),
                                "AES-GCM 加密",
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    override fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray? {
        requireGcmArguments(key, nonce)
        if (ciphertext.size < AES_GCM_TAG_LENGTH) return null
        val out = ByteArray(ciphertext.size - AES_GCM_TAG_LENGTH)
        val result =
            key.pin { k ->
                nonce.pin { n ->
                    ciphertext.pin { c ->
                        associatedData.pin { a ->
                            out.pin { o -> gorc_aes_gcm_open(k, n, c, ciphertext.size.convert(), a, associatedData.size.convert(), o) }
                        }
                    }
                }
            }
        if (result == GORC_ERR_AUTH_FAILED) return null
        checkEngineResult(result, "AES-GCM 解密")
        return out
    }

    override fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray {
        require(length > 0 && memoryKiB > 0 && iterations > 0 && parallelism > 0) { "Argon2id 参数无效" }
        val out = ByteArray(length)
        password.pin { p ->
            salt.pin { s ->
                out.pin { o ->
                    checkEngineResult(
                        gorc_argon2id(
                            p,
                            password.size.convert(),
                            s,
                            salt.size.convert(),
                            memoryKiB.convert(),
                            iterations.convert(),
                            parallelism.convert(),
                            o,
                            length.convert(),
                        ),
                        "Argon2id",
                    )
                }
            }
        }
        return out
    }

    override fun p256ScalarReduce(bytes: ByteArray): ByteArray {
        require(bytes.isNotEmpty()) { "P-256 标量取模的输入不能为空" }
        val out = ByteArray(P256_SCALAR_LENGTH)
        bytes.pin { b -> out.pin { o -> checkEngineResult(gorc_p256_scalar_reduce(b, bytes.size.convert(), o), "P-256 标量取模") } }
        return out
    }

    override fun p256RandomScalar(): ByteArray {
        val out = ByteArray(P256_SCALAR_LENGTH)
        out.pin { o -> checkEngineResult(gorc_p256_scalar_random(o), "P-256 随机标量") }
        return out
    }

    override fun p256MulBase(scalar: ByteArray): ByteArray {
        requireLength(scalar, P256_SCALAR_LENGTH, "P-256 标量")
        val out = ByteArray(P256_POINT_LENGTH)
        scalar.pin { s -> out.pin { o -> checkEngineResult(gorc_p256_mul_base(s, o), "P-256 k·G") } }
        return out
    }

    override fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray {
        requireLength(scalar, P256_SCALAR_LENGTH, "P-256 标量")
        requireLength(point, P256_POINT_LENGTH, "P-256 点")
        val out = ByteArray(P256_POINT_LENGTH)
        scalar.pin { s -> point.pin { p -> out.pin { o -> checkEngineResult(gorc_p256_mul(s, p, o), "P-256 k·P") } } }
        return out
    }

    override fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = combine(a, b, subtract = false)

    override fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = combine(a, b, subtract = true)

    override fun p256IsValidPoint(point: ByteArray): Boolean {
        if (point.size != P256_POINT_LENGTH) return false
        return checkEngineResult(point.pin { p -> gorc_p256_point_check(p) }, "P-256 点校验") == 1
    }

    private fun combine(
        a: ByteArray,
        b: ByteArray,
        subtract: Boolean,
    ): ByteArray {
        requireLength(a, P256_POINT_LENGTH, "P-256 点")
        requireLength(b, P256_POINT_LENGTH, "P-256 点")
        val out = ByteArray(P256_POINT_LENGTH)
        a.pin { x ->
            b.pin { y ->
                out.pin { o ->
                    val result = if (subtract) gorc_p256_sub(x, y, o) else gorc_p256_add(x, y, o)
                    checkEngineResult(result, if (subtract) "P-256 点减" else "P-256 点加")
                }
            }
        }
        return out
    }
}

/** 空数组没有可取地址的元素，传 NULL（C API 允许长度为 0 时为 NULL）。 */
@OptIn(ExperimentalForeignApi::class)
private inline fun <R> ByteArray.pin(block: (CPointer<UByteVar>?) -> R): R =
    if (isEmpty()) block(null) else usePinned { block(it.addressOf(0).reinterpret()) }
