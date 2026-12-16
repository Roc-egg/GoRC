// 握手与 Sealed 消息用的对称原语（engine.h：gorc_hmac_sha256、gorc_hkdf_sha256、gorc_aes_gcm_*、gorc_argon2id），
// 全部委托 OpenSSL 3.5（ADR-017）。这里只做参数校验与资源管理，不实现任何算法。
//
// OpenSSL 是 C 库不会抛异常；本文件也不做会抛异常的分配，因此 C 边界上不需要 try/catch。
#include <openssl/core_names.h>
#include <openssl/crypto.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/kdf.h>
#include <openssl/params.h>

#include <memory>

#include "gorc/engine.h"

namespace {

struct KdfDeleter {
    void operator()(EVP_KDF *kdf) const { EVP_KDF_free(kdf); }
};
struct KdfCtxDeleter {
    void operator()(EVP_KDF_CTX *context) const { EVP_KDF_CTX_free(context); }
};
struct CipherCtxDeleter {
    void operator()(EVP_CIPHER_CTX *context) const { EVP_CIPHER_CTX_free(context); }
};
using KdfPtr = std::unique_ptr<EVP_KDF, KdfDeleter>;
using KdfCtxPtr = std::unique_ptr<EVP_KDF_CTX, KdfCtxDeleter>;
using CipherCtxPtr = std::unique_ptr<EVP_CIPHER_CTX, CipherCtxDeleter>;

// OpenSSL 的 OSSL_PARAM 与 EVP 接口不接受 NULL 数据指针，即使长度为 0；空输入统一指向这个字节。
const uint8_t kEmpty = 0;

const uint8_t *orEmpty(const uint8_t *bytes) { return bytes != nullptr ? bytes : &kEmpty; }

// 长度为 0 时允许 NULL，否则必须有数据。
bool validInput(const uint8_t *bytes, size_t length) { return bytes != nullptr || length == 0; }

void *mutableBytes(const uint8_t *bytes) { return const_cast<uint8_t *>(orEmpty(bytes)); }

KdfCtxPtr newKdf(const char *name) {
    KdfPtr kdf(EVP_KDF_fetch(nullptr, name, nullptr));
    if (!kdf) return nullptr;
    return KdfCtxPtr(EVP_KDF_CTX_new(kdf.get()));
}

}  // namespace

extern "C" {

GORC_API int gorc_hmac_sha256(const uint8_t *key, size_t key_length, const uint8_t *data, size_t length, uint8_t *out) {
    if (!validInput(key, key_length) || !validInput(data, length) || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    size_t written = 0;
    const unsigned char *result = EVP_Q_mac(nullptr, "HMAC", nullptr, "SHA256", nullptr, orEmpty(key), key_length,
                                            orEmpty(data), length, out, GORC_HMAC_SHA256_LENGTH, &written);
    return result != nullptr && written == GORC_HMAC_SHA256_LENGTH ? GORC_OK : GORC_ERR_INTERNAL;
}

GORC_API int gorc_hkdf_sha256(const uint8_t *ikm, size_t ikm_length, const uint8_t *salt, size_t salt_length,
                              const uint8_t *info, size_t info_length, uint8_t *out, size_t out_length) {
    if (!validInput(ikm, ikm_length) || !validInput(salt, salt_length) || !validInput(info, info_length) ||
        out == nullptr || out_length == 0 || out_length > GORC_HKDF_SHA256_MAX_LENGTH) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    KdfCtxPtr context = newKdf("HKDF");
    if (!context) return GORC_ERR_INTERNAL;
    OSSL_PARAM params[5];
    size_t count = 0;
    params[count++] = OSSL_PARAM_construct_utf8_string(OSSL_KDF_PARAM_DIGEST, const_cast<char *>("SHA256"), 0);
    params[count++] = OSSL_PARAM_construct_octet_string(OSSL_KDF_PARAM_KEY, mutableBytes(ikm), ikm_length);
    // 空盐不传：OpenSSL 按 RFC 5869 使用 HashLen 个零字节，与 HMAC 对空密钥的处理结果相同。
    if (salt_length > 0) {
        params[count++] = OSSL_PARAM_construct_octet_string(OSSL_KDF_PARAM_SALT, mutableBytes(salt), salt_length);
    }
    if (info_length > 0) {
        params[count++] = OSSL_PARAM_construct_octet_string(OSSL_KDF_PARAM_INFO, mutableBytes(info), info_length);
    }
    params[count] = OSSL_PARAM_construct_end();
    if (EVP_KDF_derive(context.get(), out, out_length, params) != 1) {
        OPENSSL_cleanse(out, out_length);
        return GORC_ERR_INTERNAL;
    }
    return GORC_OK;
}

GORC_API int gorc_aes_gcm_seal(const uint8_t *key, const uint8_t *nonce, const uint8_t *plaintext, size_t length,
                               const uint8_t *aad, size_t aad_length, uint8_t *out) {
    if (key == nullptr || nonce == nullptr || !validInput(plaintext, length) || !validInput(aad, aad_length) ||
        out == nullptr || length > GORC_AES_GCM_MAX_LENGTH || aad_length > GORC_AES_GCM_MAX_LENGTH) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    CipherCtxPtr context(EVP_CIPHER_CTX_new());
    if (!context) return GORC_ERR_INTERNAL;
    // AES-GCM 默认 IV 长度就是 12 字节，不需要额外设置。
    if (EVP_EncryptInit_ex2(context.get(), EVP_aes_256_gcm(), key, nonce, nullptr) != 1) return GORC_ERR_INTERNAL;
    int written = 0;
    if (aad_length > 0 &&
        EVP_EncryptUpdate(context.get(), nullptr, &written, aad, static_cast<int>(aad_length)) != 1) {
        return GORC_ERR_INTERNAL;
    }
    int produced = 0;
    if (length > 0 && EVP_EncryptUpdate(context.get(), out, &produced, plaintext, static_cast<int>(length)) != 1) {
        return GORC_ERR_INTERNAL;
    }
    int tail = 0;
    if (EVP_EncryptFinal_ex(context.get(), out + produced, &tail) != 1 ||
        static_cast<size_t>(produced + tail) != length ||
        EVP_CIPHER_CTX_ctrl(context.get(), EVP_CTRL_GCM_GET_TAG, GORC_AES_GCM_TAG_LENGTH, out + length) != 1) {
        OPENSSL_cleanse(out, length + GORC_AES_GCM_TAG_LENGTH);
        return GORC_ERR_INTERNAL;
    }
    return GORC_OK;
}

GORC_API int gorc_aes_gcm_open(const uint8_t *key, const uint8_t *nonce, const uint8_t *ciphertext, size_t length,
                               const uint8_t *aad, size_t aad_length, uint8_t *out) {
    if (key == nullptr || nonce == nullptr || ciphertext == nullptr || length < GORC_AES_GCM_TAG_LENGTH ||
        !validInput(aad, aad_length) || length > GORC_AES_GCM_MAX_LENGTH + GORC_AES_GCM_TAG_LENGTH ||
        aad_length > GORC_AES_GCM_MAX_LENGTH) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    const size_t plainLength = length - GORC_AES_GCM_TAG_LENGTH;
    if (out == nullptr && plainLength > 0) return GORC_ERR_INVALID_ARGUMENT;
    uint8_t scratch = 0;
    uint8_t *target = out != nullptr ? out : &scratch;
    CipherCtxPtr context(EVP_CIPHER_CTX_new());
    if (!context) return GORC_ERR_INTERNAL;
    if (EVP_DecryptInit_ex2(context.get(), EVP_aes_256_gcm(), key, nonce, nullptr) != 1) return GORC_ERR_INTERNAL;
    int written = 0;
    if (aad_length > 0 &&
        EVP_DecryptUpdate(context.get(), nullptr, &written, aad, static_cast<int>(aad_length)) != 1) {
        return GORC_ERR_INTERNAL;
    }
    int produced = 0;
    if (plainLength > 0 &&
        EVP_DecryptUpdate(context.get(), target, &produced, ciphertext, static_cast<int>(plainLength)) != 1) {
        OPENSSL_cleanse(target, plainLength);
        return GORC_ERR_INTERNAL;
    }
    if (EVP_CIPHER_CTX_ctrl(context.get(), EVP_CTRL_GCM_SET_TAG, GORC_AES_GCM_TAG_LENGTH,
                            const_cast<uint8_t *>(ciphertext + plainLength)) != 1) {
        OPENSSL_cleanse(target, plainLength);
        return GORC_ERR_INTERNAL;
    }
    int tail = 0;
    // 标签校验在 Final 里完成；失败时已经写出的明文未经认证，必须清零，调用方也不能使用。
    if (EVP_DecryptFinal_ex(context.get(), target + produced, &tail) != 1) {
        if (plainLength > 0) OPENSSL_cleanse(target, plainLength);
        ERR_clear_error();
        return GORC_ERR_AUTH_FAILED;
    }
    return GORC_OK;
}

GORC_API int gorc_argon2id(const uint8_t *password, size_t password_length, const uint8_t *salt, size_t salt_length,
                           uint32_t memory_kib, uint32_t iterations, uint32_t parallelism, uint8_t *out,
                           size_t out_length) {
    // OpenSSL 要求盐至少 8 字节、输出至少 4 字节、内存不少于 8 × lane 数（RFC 9106 §3.1）。
    if (!validInput(password, password_length) || salt == nullptr || salt_length < 8 || out == nullptr ||
        out_length < 4 || out_length > GORC_ARGON2ID_MAX_LENGTH || iterations < 1 ||
        iterations > GORC_ARGON2ID_MAX_ITERATIONS || parallelism < 1 || parallelism > GORC_ARGON2ID_MAX_PARALLELISM ||
        memory_kib > GORC_ARGON2ID_MAX_MEMORY_KIB || memory_kib < 8u * parallelism) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    KdfCtxPtr context = newKdf("ARGON2ID");
    if (!context) return GORC_ERR_INTERNAL;
    // 单线程：多线程需要先调用 OSSL_set_max_threads，且 lane 数不变时结果相同；握手只算一次，不值得引入线程池。
    uint32_t threads = 1;
    OSSL_PARAM params[] = {
        OSSL_PARAM_construct_octet_string(OSSL_KDF_PARAM_PASSWORD, mutableBytes(password), password_length),
        OSSL_PARAM_construct_octet_string(OSSL_KDF_PARAM_SALT, mutableBytes(salt), salt_length),
        OSSL_PARAM_construct_uint32(OSSL_KDF_PARAM_ITER, &iterations),
        OSSL_PARAM_construct_uint32(OSSL_KDF_PARAM_ARGON2_LANES, &parallelism),
        OSSL_PARAM_construct_uint32(OSSL_KDF_PARAM_THREADS, &threads),
        OSSL_PARAM_construct_uint32(OSSL_KDF_PARAM_ARGON2_MEMCOST, &memory_kib),
        OSSL_PARAM_construct_end(),
    };
    if (EVP_KDF_derive(context.get(), out, out_length, params) != 1) {
        OPENSSL_cleanse(out, out_length);
        return GORC_ERR_INTERNAL;
    }
    return GORC_OK;
}

}  // extern "C"
