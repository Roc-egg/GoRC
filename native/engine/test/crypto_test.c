/* 密码学原语的已知答案测试：RFC 8032 §7.1 TEST 1/2（Ed25519）与 FIPS 180-2 "abc"（SHA-256）。 */
#include <stdio.h>
#include <string.h>

#include "gorc/engine.h"

static int failures = 0;

static void unhex(const char *hex, unsigned char *out) {
    for (size_t i = 0; hex[2 * i] && hex[2 * i + 1]; ++i) {
        unsigned int byte = 0;
        sscanf(hex + 2 * i, "%2x", &byte);
        out[i] = (unsigned char)byte;
    }
}

static void expectBytes(const char *what, const unsigned char *actual, const char *expectedHex, size_t length) {
    unsigned char expected[128];
    unhex(expectedHex, expected);
    if (memcmp(actual, expected, length) != 0) {
        fprintf(stderr, "不符：%s\n", what);
        ++failures;
    }
}

static void testVector(const char *name, const char *seedHex, const char *publicHex, const char *messageHex,
                       size_t messageLength, const char *signatureHex) {
    unsigned char seed[32], publicKey[32], message[64], signature[64], expectedSignature[64];
    unhex(seedHex, seed);
    unhex(messageHex, message);
    if (gorc_ed25519_public_key(seed, publicKey) != GORC_OK) ++failures;
    expectBytes(name, publicKey, publicHex, 32);
    if (gorc_ed25519_sign(seed, message, messageLength, signature) != GORC_OK) ++failures;
    expectBytes(name, signature, signatureHex, 64);
    unhex(signatureHex, expectedSignature);
    if (gorc_ed25519_verify(publicKey, message, messageLength, expectedSignature) != 1) {
        fprintf(stderr, "验证失败：%s\n", name);
        ++failures;
    }
    expectedSignature[0] ^= 1;
    if (gorc_ed25519_verify(publicKey, message, messageLength, expectedSignature) != 0) {
        fprintf(stderr, "篡改的签名被接受：%s\n", name);
        ++failures;
    }
}

int main(void) {
    testVector("RFC 8032 TEST 1",
               "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
               "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "", 0,
               "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
    testVector("RFC 8032 TEST 2",
               "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
               "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72", 1,
               "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00");

    unsigned char digest[32];
    if (gorc_sha256((const unsigned char *)"abc", 3, digest) != GORC_OK) ++failures;
    expectBytes("SHA-256(\"abc\")", digest, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", 32);

    unsigned char seed[32], publicKey[32], signature[64];
    const unsigned char message[] = "GoRC";
    if (gorc_ed25519_generate(seed, publicKey) != GORC_OK ||
        gorc_ed25519_sign(seed, message, 4, signature) != GORC_OK ||
        gorc_ed25519_verify(publicKey, message, 4, signature) != 1) {
        fprintf(stderr, "生成的密钥对无法签名验证\n");
        ++failures;
    }
    unsigned char a[32] = {0}, b[32] = {0};
    if (gorc_random(a, sizeof(a)) != GORC_OK || gorc_random(b, sizeof(b)) != GORC_OK || memcmp(a, b, 32) == 0) {
        fprintf(stderr, "随机数异常\n");
        ++failures;
    }
    if (gorc_random(a, GORC_RANDOM_MAX_LENGTH + 1) != GORC_ERR_INVALID_ARGUMENT) ++failures;

    if (failures == 0) printf("crypto_test：全部通过\n");
    return failures == 0 ? 0 : 1;
}
