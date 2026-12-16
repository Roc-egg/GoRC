/*
 * 密码学原语的已知答案测试：
 * - B2：RFC 8032 §7.1 TEST 1/2（Ed25519）与 FIPS 180-2 "abc"（SHA-256）；
 * - B3：RFC 4231（HMAC-SHA256）、RFC 5869（HKDF）、GCM 规范测试用例（AES-256-GCM）、RFC 9106 输入的 Argon2id
 *   （OpenSSL evpkdf_argon2.txt 中不带 secret/ad 的一条）、RFC 9383 附录 C 的 SPAKE2+ P-256 点运算。
 */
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
    unsigned char expected[256];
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

static void expectResult(const char *what, int actual, int expected) {
    if (actual != expected) {
        fprintf(stderr, "返回值不符：%s（%d，期望 %d）\n", what, actual, expected);
        ++failures;
    }
}

/* RFC 4231 §4.2、§4.3。 */
static void testHmac(void) {
    unsigned char key[20], mac[32];
    memset(key, 0x0b, sizeof(key));
    expectResult("HMAC TC1", gorc_hmac_sha256(key, sizeof(key), (const unsigned char *)"Hi There", 8, mac), GORC_OK);
    expectBytes("RFC 4231 TC1", mac, "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7", 32);
    const char *data = "what do ya want for nothing?";
    expectResult("HMAC TC2",
                 gorc_hmac_sha256((const unsigned char *)"Jefe", 4, (const unsigned char *)data, strlen(data), mac),
                 GORC_OK);
    expectBytes("RFC 4231 TC2", mac, "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", 32);
}

/* RFC 5869 附录 A.1、A.3（空盐、空 info）。 */
static void testHkdf(void) {
    unsigned char ikm[22], salt[13], info[10], okm[42];
    memset(ikm, 0x0b, sizeof(ikm));
    for (int i = 0; i < 13; ++i) salt[i] = (unsigned char)i;
    for (int i = 0; i < 10; ++i) info[i] = (unsigned char)(0xf0 + i);
    expectResult("HKDF A.1", gorc_hkdf_sha256(ikm, sizeof(ikm), salt, sizeof(salt), info, sizeof(info), okm, 42), GORC_OK);
    expectBytes("RFC 5869 A.1", okm, "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", 42);
    expectResult("HKDF A.3", gorc_hkdf_sha256(ikm, sizeof(ikm), NULL, 0, NULL, 0, okm, 42), GORC_OK);
    expectBytes("RFC 5869 A.3", okm, "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", 42);
    expectResult("HKDF 超长输出", gorc_hkdf_sha256(ikm, sizeof(ikm), NULL, 0, NULL, 0, okm, GORC_HKDF_SHA256_MAX_LENGTH + 1),
                 GORC_ERR_INVALID_ARGUMENT);
}

/* GCM 规范（McGrew & Viega）测试用例 13、16，与 OpenSSL evpciph_aes_common.txt 一致；并验证篡改被拒。 */
static void testAesGcm(void) {
    unsigned char zeroKey[32] = {0}, zeroNonce[12] = {0}, tagOnly[16];
    expectResult("GCM TC13 加密", gorc_aes_gcm_seal(zeroKey, zeroNonce, NULL, 0, NULL, 0, tagOnly), GORC_OK);
    expectBytes("GCM TC13", tagOnly, "530f8afbc74536b9a963b4f1c4cb738b", 16);
    expectResult("GCM TC13 解密", gorc_aes_gcm_open(zeroKey, zeroNonce, tagOnly, 16, NULL, 0, NULL), GORC_OK);

    unsigned char key[32], nonce[12], plaintext[60], aad[20], sealed[76], opened[60];
    unhex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308", key);
    unhex("cafebabefacedbaddecaf888", nonce);
    unhex("d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a721c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39",
          plaintext);
    unhex("feedfacedeadbeeffeedfacedeadbeefabaddad2", aad);
    expectResult("GCM TC16 加密", gorc_aes_gcm_seal(key, nonce, plaintext, 60, aad, 20, sealed), GORC_OK);
    expectBytes("GCM TC16", sealed,
                "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662"
                "76fc6ece0f4e1768cddf8853bb2d551b",
                76);
    expectResult("GCM TC16 解密", gorc_aes_gcm_open(key, nonce, sealed, 76, aad, 20, opened), GORC_OK);
    if (memcmp(opened, plaintext, 60) != 0) {
        fprintf(stderr, "GCM TC16 解密结果不符\n");
        ++failures;
    }
    sealed[3] ^= 1;
    expectResult("GCM 篡改密文", gorc_aes_gcm_open(key, nonce, sealed, 76, aad, 20, opened), GORC_ERR_AUTH_FAILED);
    sealed[3] ^= 1;
    aad[0] ^= 1;
    expectResult("GCM 篡改附加数据", gorc_aes_gcm_open(key, nonce, sealed, 76, aad, 20, opened), GORC_ERR_AUTH_FAILED);
    expectResult("GCM 密文短于标签", gorc_aes_gcm_open(key, nonce, sealed, 15, NULL, 0, opened), GORC_ERR_INVALID_ARGUMENT);
}

/* RFC 9106 §5.3 的口令与盐，去掉 secret 与 ad（OpenSSL evpkdf_argon2.txt）。 */
static void testArgon2id(void) {
    unsigned char password[32], salt[16], out[32];
    memset(password, 0x01, sizeof(password));
    memset(salt, 0x02, sizeof(salt));
    expectResult("Argon2id", gorc_argon2id(password, 32, salt, 16, 32, 3, 4, out, 32), GORC_OK);
    expectBytes("Argon2id 已知答案", out, "03aab965c12001c9d7d0d2de33192c0494b684bb148196d73c1df1acaf6d0c2e", 32);
    expectResult("Argon2id 内存不足 8×lane", gorc_argon2id(password, 32, salt, 16, 31, 3, 4, out, 32),
                 GORC_ERR_INVALID_ARGUMENT);
    expectResult("Argon2id 盐过短", gorc_argon2id(password, 32, salt, 7, 32, 3, 4, out, 32), GORC_ERR_INVALID_ARGUMENT);
}

static void expectPointOp(const char *what, int result, const unsigned char *point, const char *expectedHex) {
    expectResult(what, result, GORC_OK);
    expectBytes(what, point, expectedHex, GORC_P256_POINT_LENGTH);
}

/* RFC 9383 附录 C（SPAKE2+-P256-SHA256-HKDF-SHA256-HMAC-SHA256）：只验证点运算部分，转录与密钥派生在 Kotlin 测试。 */
static void testP256Spake2Plus(void) {
    const char *mHex = "04886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f5ff355163e43ce224e0b0e65ff02ac8e5c7be09419c785e0ca547d55a12e2d20";
    const char *nHex = "04d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b4907d60aa6bfade45008a636337f5168c64d9bd36034808cd564490b1e656edbe7";
    const char *lHex = "04eb7c9db3d9a9eb1f8adab81b5794c1f13ae3e225efbe91ea487425854c7fc00f00bfedcbd09b2400142d40a14f2064ef31dfaa903b91d1faea7093d835966efd";
    const char *xShareHex = "04ef3bd051bf78a2234ec0df197f7828060fe9856503579bb1733009042c15c0c1de127727f418b5966afadfdd95a6e4591d171056b333dab97a79c7193e341727";
    const char *yShareHex = "04c0f65da0d11927bdf5d560c69e1d7d939a05b0e88291887d679fcadea75810fb5cc1ca7494db39e82ff2f50665255d76173e09986ab46742c798a9a68437b048";
    const char *zHex = "04bbfce7dd7f277819c8da21544afb7964705569bdf12fb92aa388059408d50091a0c5f1d3127f56813b5337f9e4e67e2ca633117a4fbd559946ab474356c41839";
    const char *vHex = "0458bf27c6bca011c9ce1930e8984a797a3419797b936629a5a937cf2f11c8b9514b82b993da8a46e664f23db7c01edc87faa530db01c2ee405230b18997f16b68";
    unsigned char m[65], n[65], l[65], w0[32], w1[32], x[32], y[32], xShare[65], yShare[65];
    unsigned char t1[65], t2[65], point[65];
    unhex(mHex, m);
    unhex(nHex, n);
    unhex(lHex, l);
    unhex("bb8e1bbcf3c48f62c08db243652ae55d3e5586053fca77102994f23ad95491b3", w0);
    unhex("7e945f34d78785b8a3ef44d0df5a1a97d6b3b460409a345ca7830387a74b1dba", w1);
    unhex("d1232c8e8693d02368976c174e2088851b8365d0d79a9eee709c6a05a2fad539", x);
    unhex("717a72348a182085109c8d3917d6c43d59b224dc6a7fc4f0483232fa6516d8b3", y);
    unhex(xShareHex, xShare);
    unhex(yShareHex, yShare);

    expectPointOp("L = w1·P", gorc_p256_mul_base(w1, point), point, lHex);
    /* 证明方：X = x·P + w0·M */
    expectResult("x·P", gorc_p256_mul_base(x, t1), GORC_OK);
    expectResult("w0·M", gorc_p256_mul(w0, m, t2), GORC_OK);
    expectPointOp("shareP", gorc_p256_add(t1, t2, point), point, xShareHex);
    /* 验证方：Y = y·P + w0·N；Z = y·(X − w0·M)；V = y·L */
    expectResult("y·P", gorc_p256_mul_base(y, t1), GORC_OK);
    expectResult("w0·N", gorc_p256_mul(w0, n, t2), GORC_OK);
    expectPointOp("shareV", gorc_p256_add(t1, t2, point), point, yShareHex);
    expectResult("w0·M", gorc_p256_mul(w0, m, t2), GORC_OK);
    expectResult("X − w0·M", gorc_p256_sub(xShare, t2, t1), GORC_OK);
    expectPointOp("验证方 Z", gorc_p256_mul(y, t1, point), point, zHex);
    expectPointOp("验证方 V", gorc_p256_mul(y, l, point), point, vHex);
    /* 证明方：Z = x·(Y − w0·N)；V = w1·(Y − w0·N) */
    expectResult("w0·N", gorc_p256_mul(w0, n, t2), GORC_OK);
    expectResult("Y − w0·N", gorc_p256_sub(yShare, t2, t1), GORC_OK);
    expectPointOp("证明方 Z", gorc_p256_mul(x, t1, point), point, zHex);
    expectPointOp("证明方 V", gorc_p256_mul(w1, t1, point), point, vHex);

    /* 校验：合法点、坐标被改的点、压缩前缀、X − X = 无穷远点。 */
    expectResult("M 在曲线上", gorc_p256_point_check(m), 1);
    memcpy(point, m, 65);
    point[64] ^= 1;
    expectResult("改动坐标的点", gorc_p256_point_check(point), 0);
    expectResult("改动坐标的点参与乘法", gorc_p256_mul(w0, point, t1), GORC_ERR_INVALID_ARGUMENT);
    memcpy(point, m, 65);
    point[0] = 0x02;
    expectResult("压缩前缀", gorc_p256_point_check(point), 0);
    expectResult("结果为无穷远点", gorc_p256_sub(m, m, point), GORC_ERR_INVALID_ARGUMENT);

    /* 标量：n + 5 取模得 5；n 本身不是合法标量；随机标量可用于乘法。 */
    unsigned char wide[33], scalar[32];
    unhex("00ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632556", wide);
    expectResult("标量取模", gorc_p256_scalar_reduce(wide, 33, scalar), GORC_OK);
    expectBytes("n + 5 mod n", scalar, "0000000000000000000000000000000000000000000000000000000000000005", 32);
    unhex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", scalar);
    expectResult("标量 = n", gorc_p256_mul_base(scalar, point), GORC_ERR_INVALID_ARGUMENT);
    expectResult("随机标量", gorc_p256_scalar_random(scalar), GORC_OK);
    expectResult("随机标量 × P", gorc_p256_mul_base(scalar, point), GORC_OK);
    expectResult("随机标量的点合法", gorc_p256_point_check(point), 1);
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

    testHmac();
    testHkdf();
    testAesGcm();
    testArgon2id();
    testP256Spake2Plus();

    if (failures == 0) printf("crypto_test：全部通过\n");
    return failures == 0 ? 0 : 1;
}
