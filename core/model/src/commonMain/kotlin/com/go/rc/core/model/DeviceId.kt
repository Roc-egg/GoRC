package com.go.rc.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.jvm.JvmInline

/**
 * 设备码：信令服务器分配、与设备身份公钥绑定的纯数字标识（docs/03-protocol-and-security.md §4）。
 *
 * 末位是 Luhn 校验位，用户手动输入时能发现单个数字抄错和相邻数字颠倒，避免把连接请求发给陌生设备。
 * 当前分配 9 位；格式允许 9–12 位，号段用尽后扩容不需要改协议。
 */
@JvmInline
@Serializable(with = DeviceIdSerializer::class)
value class DeviceId private constructor(
    val value: String,
) {
    /** 从左起每 3 位一组、以空格分隔，例如 `123 456 789`。 */
    fun formatted(): String = value.chunked(GROUP_SIZE).joinToString(" ")

    override fun toString(): String = value

    companion object {
        /** 设备码最短长度（含校验位）。 */
        const val MIN_LENGTH = 9

        /** 设备码最长长度（含校验位）。 */
        const val MAX_LENGTH = 12

        private const val GROUP_SIZE = 3

        /** 解析用户输入：忽略空格和连字符；长度、首位或校验位不合法时返回 null。 */
        fun parse(input: String): DeviceId? {
            val digits = input.filterNot { it == ' ' || it == '-' }
            val valid =
                digits.length in MIN_LENGTH..MAX_LENGTH &&
                    digits.all { it in '0'..'9' } &&
                    digits[0] != '0' &&
                    luhnCheckDigit(digits.dropLast(1)) == digits.last()
            return if (valid) DeviceId(digits) else null
        }

        /** 由不含校验位的号码主体生成设备码，供服务端分配号码时使用。 */
        fun fromBody(body: String): DeviceId {
            require(body.length in (MIN_LENGTH - 1) until MAX_LENGTH) { "号码主体长度必须为 ${MIN_LENGTH - 1}–${MAX_LENGTH - 1} 位" }
            require(body.all { it in '0'..'9' }) { "号码主体只能包含数字" }
            require(body[0] != '0') { "号码主体首位不能为 0" }
            return DeviceId(body + luhnCheckDigit(body))
        }

        /** 计算 Luhn 校验位：从右向左，紧挨校验位的那一位起每隔一位乘 2，乘积大于 9 时减 9。 */
        internal fun luhnCheckDigit(body: String): Char {
            var sum = 0
            for (offset in body.indices) {
                val digit = body[body.length - 1 - offset] - '0'
                sum +=
                    if (offset % 2 == 0) {
                        val doubled = digit * 2
                        if (doubled > 9) doubled - 9 else doubled
                    } else {
                        digit
                    }
            }
            return '0' + (10 - sum % 10) % 10
        }
    }
}

/** 设备码在 JSON 中按纯数字字符串传输，反序列化时同样校验格式。 */
internal object DeviceIdSerializer : KSerializer<DeviceId> {
    override val descriptor = PrimitiveSerialDescriptor("com.go.rc.DeviceId", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: DeviceId,
    ) = encoder.encodeString(value.value)

    override fun deserialize(decoder: Decoder): DeviceId {
        val raw = decoder.decodeString()
        return DeviceId.parse(raw) ?: throw SerializationException("非法设备码：$raw")
    }
}
