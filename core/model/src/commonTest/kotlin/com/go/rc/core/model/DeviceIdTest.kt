package com.go.rc.core.model

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeviceIdTest {
    @Test
    fun luhnCheckDigitMatchesReferenceValue() {
        // 79927398713 是 Luhn 算法的公开示例号码。
        assertEquals('3', DeviceId.luhnCheckDigit("7992739871"))
    }

    @Test
    fun fromBodyAppendsCheckDigitAndParsesBack() {
        val id = DeviceId.fromBody("12345678")
        assertEquals(9, id.value.length)
        assertEquals(id, DeviceId.parse(id.value))
    }

    @Test
    fun parseIgnoresSpacesAndDashes() {
        val id = DeviceId.fromBody("12345678")
        val typed = id.value.substring(0, 3) + " " + id.value.substring(3, 6) + "-" + id.value.substring(6)
        assertEquals(id, DeviceId.parse(typed))
    }

    @Test
    fun parseRejectsSingleDigitTypo() {
        val id = DeviceId.fromBody("12345678").value
        val wrongDigit = if (id[4] == '9') '0' else id[4] + 1
        assertNull(DeviceId.parse(id.substring(0, 4) + wrongDigit + id.substring(5)))
    }

    @Test
    fun parseRejectsAdjacentTransposition() {
        val id = DeviceId.fromBody("12345678").value
        val swapped = id.substring(0, 2) + id[3] + id[2] + id.substring(4)
        assertNull(DeviceId.parse(swapped))
    }

    @Test
    fun parseRejectsBadShapes() {
        assertNull(DeviceId.parse(""))
        assertNull(DeviceId.parse("12345"))
        assertNull(DeviceId.parse("1234567890123"))
        assertNull(DeviceId.parse("12345678a"))
        // 首位为 0 时即使校验位正确也拒绝。
        assertNull(DeviceId.parse("01234567" + DeviceId.luhnCheckDigit("01234567")))
    }

    @Test
    fun formattedGroupsByThree() {
        val id = assertNotNull(DeviceId.parse(DeviceId.fromBody("12345678").value))
        assertEquals(id.value.chunked(3).joinToString(" "), id.formatted())
        assertEquals(11, id.formatted().length)
    }

    @Test
    fun serializesAsPlainStringAndValidatesOnDecode() {
        val id = DeviceId.fromBody("98765432")
        val json = Json.encodeToString(DeviceId.serializer(), id)
        assertEquals("\"${id.value}\"", json)
        assertEquals(id, Json.decodeFromString(DeviceId.serializer(), json))
        // 12345678 的校验位是 2，末位写成 9 必须拒绝。
        assertEquals("123456782", DeviceId.fromBody("12345678").value)
        assertFailsWith<SerializationException> { Json.decodeFromString(DeviceId.serializer(), "\"123456789\"") }
    }
}
