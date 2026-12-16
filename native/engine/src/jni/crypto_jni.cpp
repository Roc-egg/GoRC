// JNI 绑定：端到端加密握手用的原语（engine.h 的 gorc_hmac_sha256、gorc_hkdf_sha256、gorc_aes_gcm_*、gorc_argon2id、
// gorc_p256_*），对应 Kotlin 的 com.go.rc.core.engine.EngineCryptoJni。
//
// 与 engine_jni.cpp 分开：那里是引擎生命周期与 B2 的身份原语，这里是 B3 的握手原语，两部分独立演进。
// 约定与 engine_jni.cpp 相同：入参拷进引擎自己的缓冲区再调用 C API，机密缓冲区用完清零；输出数组的长度由
// Kotlin 侧按 C API 的要求分配，这里再校验一次。返回 GORC_OK / GORC_ERR_*。
#include "jni/crypto_jni.hpp"

#include <algorithm>
#include <cstdint>
#include <vector>

#include "gorc/engine.h"

namespace gorc::jni {
namespace {

constexpr const char *kCryptoClass = "com/go/rc/core/engine/EngineCryptoJni";

// Java 数组的本地副本，析构时清零：入参可能是密钥、口令或会话明文。
class Bytes {
  public:
    Bytes(JNIEnv *env, jbyteArray array) {
        if (array == nullptr) return;
        const jsize length = env->GetArrayLength(array);
        bytes_.resize(static_cast<size_t>(length));
        if (length > 0) env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte *>(bytes_.data()));
        valid_ = true;
    }
    explicit Bytes(size_t length) : bytes_(length), valid_(true) {}
    ~Bytes() { std::fill(bytes_.begin(), bytes_.end(), uint8_t{0}); }
    Bytes(const Bytes &) = delete;
    Bytes &operator=(const Bytes &) = delete;

    bool valid() const { return valid_; }
    size_t size() const { return bytes_.size(); }
    // 空数组给 NULL：C API 允许长度为 0 时传 NULL。
    const uint8_t *data() const { return bytes_.empty() ? nullptr : bytes_.data(); }
    uint8_t *mutableData() { return bytes_.data(); }

  private:
    std::vector<uint8_t> bytes_;
    bool valid_ = false;
};

size_t lengthOf(JNIEnv *env, jbyteArray array) {
    return array == nullptr ? 0 : static_cast<size_t>(env->GetArrayLength(array));
}

bool hasLength(JNIEnv *env, jbyteArray array, size_t length) {
    return array != nullptr && lengthOf(env, array) == length;
}

void copyOut(JNIEnv *env, jbyteArray array, const Bytes &bytes) {
    if (bytes.size() > 0) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte *>(bytes.data()));
    }
}

// C++ 异常（如分配失败）不得穿过 JNI 边界。
template <typename Body>
jint guarded(Body body) noexcept {
    try {
        return body();
    } catch (...) {
        return GORC_ERR_INTERNAL;
    }
}

jint hmacSha256(JNIEnv *env, jclass, jbyteArray keyArray, jbyteArray dataArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, out, GORC_HMAC_SHA256_LENGTH)) return GORC_ERR_INVALID_ARGUMENT;
        const Bytes key(env, keyArray);
        const Bytes data(env, dataArray);
        if (!key.valid() || !data.valid()) return GORC_ERR_INVALID_ARGUMENT;
        Bytes mac(GORC_HMAC_SHA256_LENGTH);
        const int result = gorc_hmac_sha256(key.data(), key.size(), data.data(), data.size(), mac.mutableData());
        if (result == GORC_OK) copyOut(env, out, mac);
        return result;
    });
}

jint hkdfSha256(JNIEnv *env, jclass, jbyteArray ikmArray, jbyteArray saltArray, jbyteArray infoArray, jbyteArray out) {
    return guarded([&]() -> jint {
        const size_t length = lengthOf(env, out);
        if (out == nullptr || length == 0 || length > GORC_HKDF_SHA256_MAX_LENGTH) return GORC_ERR_INVALID_ARGUMENT;
        const Bytes ikm(env, ikmArray);
        const Bytes salt(env, saltArray);
        const Bytes info(env, infoArray);
        if (!ikm.valid() || !salt.valid() || !info.valid()) return GORC_ERR_INVALID_ARGUMENT;
        Bytes okm(length);
        const int result = gorc_hkdf_sha256(ikm.data(), ikm.size(), salt.data(), salt.size(), info.data(), info.size(),
                                            okm.mutableData(), okm.size());
        if (result == GORC_OK) copyOut(env, out, okm);
        return result;
    });
}

jint aesGcmSeal(JNIEnv *env, jclass, jbyteArray keyArray, jbyteArray nonceArray, jbyteArray plaintextArray,
                jbyteArray aadArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, keyArray, GORC_AES_256_KEY_LENGTH) || !hasLength(env, nonceArray, GORC_AES_GCM_NONCE_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        const Bytes key(env, keyArray);
        const Bytes nonce(env, nonceArray);
        const Bytes plaintext(env, plaintextArray);
        const Bytes aad(env, aadArray);
        if (!plaintext.valid() || !aad.valid() || plaintext.size() > GORC_AES_GCM_MAX_LENGTH ||
            !hasLength(env, out, plaintext.size() + GORC_AES_GCM_TAG_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        Bytes sealed(plaintext.size() + GORC_AES_GCM_TAG_LENGTH);
        const int result = gorc_aes_gcm_seal(key.data(), nonce.data(), plaintext.data(), plaintext.size(), aad.data(),
                                             aad.size(), sealed.mutableData());
        if (result == GORC_OK) copyOut(env, out, sealed);
        return result;
    });
}

jint aesGcmOpen(JNIEnv *env, jclass, jbyteArray keyArray, jbyteArray nonceArray, jbyteArray ciphertextArray,
                jbyteArray aadArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, keyArray, GORC_AES_256_KEY_LENGTH) || !hasLength(env, nonceArray, GORC_AES_GCM_NONCE_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        const Bytes key(env, keyArray);
        const Bytes nonce(env, nonceArray);
        const Bytes ciphertext(env, ciphertextArray);
        const Bytes aad(env, aadArray);
        if (!ciphertext.valid() || !aad.valid() || ciphertext.size() < GORC_AES_GCM_TAG_LENGTH ||
            !hasLength(env, out, ciphertext.size() - GORC_AES_GCM_TAG_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        Bytes plaintext(ciphertext.size() - GORC_AES_GCM_TAG_LENGTH);
        uint8_t *target = plaintext.size() > 0 ? plaintext.mutableData() : nullptr;
        const int result = gorc_aes_gcm_open(key.data(), nonce.data(), ciphertext.data(), ciphertext.size(), aad.data(),
                                             aad.size(), target);
        // 认证失败时不回写任何内容。
        if (result == GORC_OK) copyOut(env, out, plaintext);
        return result;
    });
}

jint argon2id(JNIEnv *env, jclass, jbyteArray passwordArray, jbyteArray saltArray, jint memoryKiB, jint iterations,
              jint parallelism, jbyteArray out) {
    return guarded([&]() -> jint {
        const size_t length = lengthOf(env, out);
        if (out == nullptr || memoryKiB <= 0 || iterations <= 0 || parallelism <= 0) return GORC_ERR_INVALID_ARGUMENT;
        const Bytes password(env, passwordArray);
        const Bytes salt(env, saltArray);
        if (!password.valid() || !salt.valid()) return GORC_ERR_INVALID_ARGUMENT;
        Bytes derived(length);
        const int result =
            gorc_argon2id(password.data(), password.size(), salt.data(), salt.size(), static_cast<uint32_t>(memoryKiB),
                          static_cast<uint32_t>(iterations), static_cast<uint32_t>(parallelism),
                          length > 0 ? derived.mutableData() : nullptr, length);
        if (result == GORC_OK) copyOut(env, out, derived);
        return result;
    });
}

jint p256ScalarReduce(JNIEnv *env, jclass, jbyteArray bytesArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, out, GORC_P256_SCALAR_LENGTH)) return GORC_ERR_INVALID_ARGUMENT;
        const Bytes bytes(env, bytesArray);
        if (!bytes.valid() || bytes.size() == 0) return GORC_ERR_INVALID_ARGUMENT;
        Bytes scalar(GORC_P256_SCALAR_LENGTH);
        const int result = gorc_p256_scalar_reduce(bytes.data(), bytes.size(), scalar.mutableData());
        if (result == GORC_OK) copyOut(env, out, scalar);
        return result;
    });
}

jint p256ScalarRandom(JNIEnv *env, jclass, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, out, GORC_P256_SCALAR_LENGTH)) return GORC_ERR_INVALID_ARGUMENT;
        Bytes scalar(GORC_P256_SCALAR_LENGTH);
        const int result = gorc_p256_scalar_random(scalar.mutableData());
        if (result == GORC_OK) copyOut(env, out, scalar);
        return result;
    });
}

jint p256MulBase(JNIEnv *env, jclass, jbyteArray scalarArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, scalarArray, GORC_P256_SCALAR_LENGTH) || !hasLength(env, out, GORC_P256_POINT_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        const Bytes scalar(env, scalarArray);
        Bytes point(GORC_P256_POINT_LENGTH);
        const int result = gorc_p256_mul_base(scalar.data(), point.mutableData());
        if (result == GORC_OK) copyOut(env, out, point);
        return result;
    });
}

jint p256Mul(JNIEnv *env, jclass, jbyteArray scalarArray, jbyteArray pointArray, jbyteArray out) {
    return guarded([&]() -> jint {
        if (!hasLength(env, scalarArray, GORC_P256_SCALAR_LENGTH) || !hasLength(env, pointArray, GORC_P256_POINT_LENGTH) ||
            !hasLength(env, out, GORC_P256_POINT_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        const Bytes scalar(env, scalarArray);
        const Bytes point(env, pointArray);
        Bytes product(GORC_P256_POINT_LENGTH);
        const int result = gorc_p256_mul(scalar.data(), point.data(), product.mutableData());
        if (result == GORC_OK) copyOut(env, out, product);
        return result;
    });
}

jint combine(JNIEnv *env, jbyteArray aArray, jbyteArray bArray, jbyteArray out, bool subtract) {
    return guarded([&]() -> jint {
        if (!hasLength(env, aArray, GORC_P256_POINT_LENGTH) || !hasLength(env, bArray, GORC_P256_POINT_LENGTH) ||
            !hasLength(env, out, GORC_P256_POINT_LENGTH)) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        const Bytes a(env, aArray);
        const Bytes b(env, bArray);
        Bytes sum(GORC_P256_POINT_LENGTH);
        const int result = subtract ? gorc_p256_sub(a.data(), b.data(), sum.mutableData())
                                    : gorc_p256_add(a.data(), b.data(), sum.mutableData());
        if (result == GORC_OK) copyOut(env, out, sum);
        return result;
    });
}

jint p256Add(JNIEnv *env, jclass, jbyteArray a, jbyteArray b, jbyteArray out) { return combine(env, a, b, out, false); }

jint p256Sub(JNIEnv *env, jclass, jbyteArray a, jbyteArray b, jbyteArray out) { return combine(env, a, b, out, true); }

jint p256PointCheck(JNIEnv *env, jclass, jbyteArray pointArray) {
    return guarded([&]() -> jint {
        if (!hasLength(env, pointArray, GORC_P256_POINT_LENGTH)) return 0;
        const Bytes point(env, pointArray);
        return gorc_p256_point_check(point.data());
    });
}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("hmacSha256"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(hmacSha256)},
    {const_cast<char *>("hkdfSha256"), const_cast<char *>("([B[B[B[B)I"), reinterpret_cast<void *>(hkdfSha256)},
    {const_cast<char *>("aesGcmSeal"), const_cast<char *>("([B[B[B[B[B)I"), reinterpret_cast<void *>(aesGcmSeal)},
    {const_cast<char *>("aesGcmOpen"), const_cast<char *>("([B[B[B[B[B)I"), reinterpret_cast<void *>(aesGcmOpen)},
    {const_cast<char *>("argon2id"), const_cast<char *>("([B[BIII[B)I"), reinterpret_cast<void *>(argon2id)},
    {const_cast<char *>("p256ScalarReduce"), const_cast<char *>("([B[B)I"), reinterpret_cast<void *>(p256ScalarReduce)},
    {const_cast<char *>("p256ScalarRandom"), const_cast<char *>("([B)I"), reinterpret_cast<void *>(p256ScalarRandom)},
    {const_cast<char *>("p256MulBase"), const_cast<char *>("([B[B)I"), reinterpret_cast<void *>(p256MulBase)},
    {const_cast<char *>("p256Mul"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(p256Mul)},
    {const_cast<char *>("p256Add"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(p256Add)},
    {const_cast<char *>("p256Sub"), const_cast<char *>("([B[B[B)I"), reinterpret_cast<void *>(p256Sub)},
    {const_cast<char *>("p256PointCheck"), const_cast<char *>("([B)I"), reinterpret_cast<void *>(p256PointCheck)},
};

}  // namespace

jint registerCryptoNatives(JNIEnv *env) {
    // 失败时保留 JVM 挂起的 NoClassDefFoundError / NoSuchMethodError，System.load 报错时能看到具体原因。
    jclass bridge = env->FindClass(kCryptoClass);
    if (bridge == nullptr) return JNI_ERR;
    const jint result = env->RegisterNatives(bridge, kMethods, sizeof(kMethods) / sizeof(kMethods[0]));
    env->DeleteLocalRef(bridge);
    return result == JNI_OK ? JNI_OK : JNI_ERR;
}

}  // namespace gorc::jni
