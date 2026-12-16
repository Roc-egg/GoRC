// SPAKE2+（RFC 9383，docs/03 §6.2）需要的最小 P-256 运算集合（engine.h：gorc_p256_*），委托 OpenSSL 的 EC_POINT 接口。
//
// 为什么只暴露这几个运算而不是整个 SPAKE2+：协议编排（转录、密钥派生顺序、确认）在 Kotlin 的 core:crypto 里，
// 便于和 Web 端（@noble）共用同一份流程；引擎只提供“标量 × 点、点加减、校验”这些原语。
//
// 常量时间：秘密标量只经 EC_POINT_mul 的单标量路径（OpenSSL 用蒙哥马利阶梯，或 P-256 专用的常量时间实现），
// 不用多标量的 wNAF 路径（非常量时间）。点加减的输入在 SPAKE2+ 中是公开份额或其与 w0·M 的组合，例外分支只在
// 无穷远点等对端恶意构造的情况下触发，这些情况本函数直接报错。
#include <openssl/bn.h>
#include <openssl/crypto.h>
#include <openssl/ec.h>
#include <openssl/err.h>
#include <openssl/obj_mac.h>

#include <memory>

#include "gorc/engine.h"

namespace {

struct GroupDeleter {
    void operator()(EC_GROUP *group) const { EC_GROUP_free(group); }
};
// 点可能由秘密标量算出（如 w0·M），释放前清零。
struct PointDeleter {
    void operator()(EC_POINT *point) const { EC_POINT_clear_free(point); }
};
struct BnDeleter {
    void operator()(BIGNUM *number) const { BN_clear_free(number); }
};
struct BnCtxDeleter {
    void operator()(BN_CTX *context) const { BN_CTX_free(context); }
};
using GroupPtr = std::unique_ptr<EC_GROUP, GroupDeleter>;
using PointPtr = std::unique_ptr<EC_POINT, PointDeleter>;
using BnPtr = std::unique_ptr<BIGNUM, BnDeleter>;
using BnCtxPtr = std::unique_ptr<BN_CTX, BnCtxDeleter>;

constexpr uint8_t kUncompressedPrefix = 0x04;

// 每次调用新建曲线对象：握手只调用十几次，换来不用考虑共享对象的线程安全与进程退出时的释放顺序。
struct Curve {
    GroupPtr group{EC_GROUP_new_by_curve_name(NID_X9_62_prime256v1)};
    BnCtxPtr context{BN_CTX_new()};

    bool ok() const { return group && context; }
    const BIGNUM *order() const { return EC_GROUP_get0_order(group.get()); }
};

enum class Decode { Ok, Invalid, Error };

// 解析 SEC1 非压缩点，并要求在曲线上、不是无穷远点；压缩与混合格式一律拒绝，避免两端对同一点有不同编码。
Decode decodePoint(const Curve &curve, const uint8_t *bytes, PointPtr &out) {
    if (bytes[0] != kUncompressedPrefix) return Decode::Invalid;
    out.reset(EC_POINT_new(curve.group.get()));
    if (!out) return Decode::Error;
    if (EC_POINT_oct2point(curve.group.get(), out.get(), bytes, GORC_P256_POINT_LENGTH, curve.context.get()) != 1) {
        // 对端发来的无效点是预期内的输入错误，不把 OpenSSL 的错误留在本线程的错误队列里。
        ERR_clear_error();
        return Decode::Invalid;
    }
    if (EC_POINT_is_at_infinity(curve.group.get(), out.get()) ||
        EC_POINT_is_on_curve(curve.group.get(), out.get(), curve.context.get()) != 1) {
        return Decode::Invalid;
    }
    return Decode::Ok;
}

int decodeError(Decode result) { return result == Decode::Invalid ? GORC_ERR_INVALID_ARGUMENT : GORC_ERR_INTERNAL; }

// 32 字节大端标量，必须小于 n。标记为常量时间，OpenSSL 内部据此选择不泄露位模式的实现。
Decode decodeScalar(const Curve &curve, const uint8_t *bytes, BnPtr &out) {
    out.reset(BN_bin2bn(bytes, GORC_P256_SCALAR_LENGTH, nullptr));
    if (!out) return Decode::Error;
    BN_set_flags(out.get(), BN_FLG_CONSTTIME);
    return BN_cmp(out.get(), curve.order()) < 0 ? Decode::Ok : Decode::Invalid;
}

int encodePoint(const Curve &curve, const EC_POINT *point, uint8_t *out) {
    // 无穷远点无法用 65 字节编码；在 SPAKE2+ 里出现它说明对端构造了恶意份额。
    if (EC_POINT_is_at_infinity(curve.group.get(), point)) return GORC_ERR_INVALID_ARGUMENT;
    const size_t written = EC_POINT_point2oct(curve.group.get(), point, POINT_CONVERSION_UNCOMPRESSED, out,
                                              GORC_P256_POINT_LENGTH, curve.context.get());
    return written == GORC_P256_POINT_LENGTH ? GORC_OK : GORC_ERR_INTERNAL;
}

int encodeScalar(const BIGNUM *scalar, uint8_t *out) {
    return BN_bn2binpad(scalar, out, GORC_P256_SCALAR_LENGTH) == GORC_P256_SCALAR_LENGTH ? GORC_OK : GORC_ERR_INTERNAL;
}

// a ± b：减法先把 b 取反再相加。
int combine(const uint8_t *a, const uint8_t *b, uint8_t *point_out, bool subtract) {
    if (a == nullptr || b == nullptr || point_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    PointPtr left, right;
    Decode decoded = decodePoint(curve, a, left);
    if (decoded != Decode::Ok) return decodeError(decoded);
    decoded = decodePoint(curve, b, right);
    if (decoded != Decode::Ok) return decodeError(decoded);
    if (subtract && EC_POINT_invert(curve.group.get(), right.get(), curve.context.get()) != 1) return GORC_ERR_INTERNAL;
    PointPtr result(EC_POINT_new(curve.group.get()));
    if (!result || EC_POINT_add(curve.group.get(), result.get(), left.get(), right.get(), curve.context.get()) != 1) {
        return GORC_ERR_INTERNAL;
    }
    return encodePoint(curve, result.get(), point_out);
}

}  // namespace

extern "C" {

GORC_API int gorc_p256_scalar_reduce(const uint8_t *bytes, size_t length, uint8_t *scalar_out) {
    if (bytes == nullptr || length == 0 || length > 1024 || scalar_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    BnPtr value(BN_bin2bn(bytes, static_cast<int>(length), nullptr));
    BnPtr reduced(BN_new());
    if (!value || !reduced) return GORC_ERR_INTERNAL;
    // 输入是口令派生的秘密（w0s、w1s），取模也按常量时间处理。
    BN_set_flags(value.get(), BN_FLG_CONSTTIME);
    BN_set_flags(reduced.get(), BN_FLG_CONSTTIME);
    if (BN_nnmod(reduced.get(), value.get(), curve.order(), curve.context.get()) != 1) return GORC_ERR_INTERNAL;
    return encodeScalar(reduced.get(), scalar_out);
}

GORC_API int gorc_p256_scalar_random(uint8_t *scalar_out) {
    if (scalar_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    BnPtr value(BN_new());
    if (!value) return GORC_ERR_INTERNAL;
    // [0, n) 内均匀取值，再排除 0（概率约 2^-256）：0 会让份额退化为 w0·M，泄露口令派生值。
    do {
        if (BN_priv_rand_range_ex(value.get(), curve.order(), 0, curve.context.get()) != 1) return GORC_ERR_INTERNAL;
    } while (BN_is_zero(value.get()));
    return encodeScalar(value.get(), scalar_out);
}

GORC_API int gorc_p256_mul_base(const uint8_t *scalar, uint8_t *point_out) {
    if (scalar == nullptr || point_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    BnPtr k;
    const Decode decoded = decodeScalar(curve, scalar, k);
    if (decoded != Decode::Ok) return decodeError(decoded);
    PointPtr result(EC_POINT_new(curve.group.get()));
    if (!result || EC_POINT_mul(curve.group.get(), result.get(), k.get(), nullptr, nullptr, curve.context.get()) != 1) {
        return GORC_ERR_INTERNAL;
    }
    return encodePoint(curve, result.get(), point_out);
}

GORC_API int gorc_p256_mul(const uint8_t *scalar, const uint8_t *point, uint8_t *point_out) {
    if (scalar == nullptr || point == nullptr || point_out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    BnPtr k;
    Decode decoded = decodeScalar(curve, scalar, k);
    if (decoded != Decode::Ok) return decodeError(decoded);
    PointPtr base;
    decoded = decodePoint(curve, point, base);
    if (decoded != Decode::Ok) return decodeError(decoded);
    PointPtr result(EC_POINT_new(curve.group.get()));
    if (!result || EC_POINT_mul(curve.group.get(), result.get(), nullptr, base.get(), k.get(), curve.context.get()) != 1) {
        return GORC_ERR_INTERNAL;
    }
    return encodePoint(curve, result.get(), point_out);
}

GORC_API int gorc_p256_add(const uint8_t *a, const uint8_t *b, uint8_t *point_out) {
    return combine(a, b, point_out, false);
}

GORC_API int gorc_p256_sub(const uint8_t *a, const uint8_t *b, uint8_t *point_out) {
    return combine(a, b, point_out, true);
}

GORC_API int gorc_p256_point_check(const uint8_t *point) {
    if (point == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    Curve curve;
    if (!curve.ok()) return GORC_ERR_INTERNAL;
    PointPtr decoded;
    switch (decodePoint(curve, point, decoded)) {
        case Decode::Ok:
            return 1;
        case Decode::Invalid:
            return 0;
        case Decode::Error:
            break;
    }
    return GORC_ERR_INTERNAL;
}

}  // extern "C"
