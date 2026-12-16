// 密码学原语（engine.h：gorc_random、gorc_sha256、gorc_ed25519_*），全部委托 OpenSSL 3.5（ADR-017）。
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/rand.h>

#include <cstring>
#include <memory>

#include "gorc/engine.h"

namespace {

struct PkeyDeleter {
    void operator()(EVP_PKEY *key) const { EVP_PKEY_free(key); }
};
struct MdCtxDeleter {
    void operator()(EVP_MD_CTX *context) const { EVP_MD_CTX_free(context); }
};
using PkeyPtr = std::unique_ptr<EVP_PKEY, PkeyDeleter>;
using MdCtxPtr = std::unique_ptr<EVP_MD_CTX, MdCtxDeleter>;

PkeyPtr privateKeyFromSeed(const uint8_t *seed) {
    return PkeyPtr(EVP_PKEY_new_raw_private_key(EVP_PKEY_ED25519, nullptr, seed, GORC_ED25519_SEED_LENGTH));
}

int publicKeyOf(EVP_PKEY *key, uint8_t *publicKeyOut) {
    size_t length = GORC_ED25519_PUBLIC_KEY_LENGTH;
    if (EVP_PKEY_get_raw_public_key(key, publicKeyOut, &length) != 1 || length != GORC_ED25519_PUBLIC_KEY_LENGTH) {
        return GORC_ERR_INTERNAL;
    }
    return GORC_OK;
}

}  // namespace

extern "C" {

GORC_API int gorc_random(uint8_t *out, size_t length) {
    if ((out == nullptr && length > 0) || length > GORC_RANDOM_MAX_LENGTH) return GORC_ERR_INVALID_ARGUMENT;
    if (length == 0) return GORC_OK;
    return RAND_bytes(out, static_cast<int>(length)) == 1 ? GORC_OK : GORC_ERR_INTERNAL;
}

GORC_API int gorc_sha256(const uint8_t *data, size_t length, uint8_t *out) {
    if ((data == nullptr && length > 0) || out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    unsigned int written = 0;
    const int ok = EVP_Digest(data, length, out, &written, EVP_sha256(), nullptr);
    return ok == 1 && written == GORC_SHA256_LENGTH ? GORC_OK : GORC_ERR_INTERNAL;
}

GORC_API int gorc_ed25519_generate(uint8_t *seed_out, uint8_t *public_key_out) {
    if (seed_out == nullptr || public_key_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    if (RAND_bytes(seed_out, GORC_ED25519_SEED_LENGTH) != 1) return GORC_ERR_INTERNAL;
    const int result = gorc_ed25519_public_key(seed_out, public_key_out);
    if (result != GORC_OK) OPENSSL_cleanse(seed_out, GORC_ED25519_SEED_LENGTH);
    return result;
}

GORC_API int gorc_ed25519_public_key(const uint8_t *seed, uint8_t *public_key_out) {
    if (seed == nullptr || public_key_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    PkeyPtr key = privateKeyFromSeed(seed);
    if (!key) return GORC_ERR_INTERNAL;
    return publicKeyOf(key.get(), public_key_out);
}

GORC_API int gorc_ed25519_sign(const uint8_t *seed, const uint8_t *message, size_t length, uint8_t *signature_out) {
    if (seed == nullptr || (message == nullptr && length > 0) || signature_out == nullptr) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    PkeyPtr key = privateKeyFromSeed(seed);
    MdCtxPtr context(EVP_MD_CTX_new());
    if (!key || !context) return GORC_ERR_INTERNAL;
    // Ed25519 不预哈希：摘要算法传 NULL，用一次性的 EVP_DigestSign。
    if (EVP_DigestSignInit(context.get(), nullptr, nullptr, nullptr, key.get()) != 1) return GORC_ERR_INTERNAL;
    size_t signatureLength = GORC_ED25519_SIGNATURE_LENGTH;
    const uint8_t empty = 0;
    if (EVP_DigestSign(context.get(), signature_out, &signatureLength, length > 0 ? message : &empty, length) != 1 ||
        signatureLength != GORC_ED25519_SIGNATURE_LENGTH) {
        return GORC_ERR_INTERNAL;
    }
    return GORC_OK;
}

GORC_API int gorc_ed25519_verify(const uint8_t *public_key, const uint8_t *message, size_t length,
                                 const uint8_t *signature) {
    if (public_key == nullptr || (message == nullptr && length > 0) || signature == nullptr) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    PkeyPtr key(EVP_PKEY_new_raw_public_key(EVP_PKEY_ED25519, nullptr, public_key, GORC_ED25519_PUBLIC_KEY_LENGTH));
    // 无法解析的公钥与错误的签名同样视为“无效”，不向调用方暴露差别。
    if (!key) return 0;
    MdCtxPtr context(EVP_MD_CTX_new());
    if (!context) return GORC_ERR_INTERNAL;
    if (EVP_DigestVerifyInit(context.get(), nullptr, nullptr, nullptr, key.get()) != 1) return 0;
    const uint8_t empty = 0;
    const int result = EVP_DigestVerify(context.get(), signature, GORC_ED25519_SIGNATURE_LENGTH,
                                        length > 0 ? message : &empty, length);
    return result == 1 ? 1 : 0;
}

}  // extern "C"
