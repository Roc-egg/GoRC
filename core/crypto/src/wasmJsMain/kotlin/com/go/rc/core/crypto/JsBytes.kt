package com.go.rc.core.crypto

// Kotlin ByteArray 与 JS Uint8Array 互转。逐字节经 JS 互操作：握手里的数据都在几 KB 以内，不值得为此引入内存视图。

internal fun ByteArray.toUint8Array(): JsAny {
    val array = jsNewUint8Array(size)
    for (index in indices) jsSetByte(array, index, this[index].toInt() and 0xff)
    return array
}

internal fun JsAny.toByteArray(): ByteArray = ByteArray(jsLength(this)) { jsGetByte(this, it).toByte() }

/** 把 JS 侧的密钥材料清零：转成 ByteArray 之后，noble 返回的数组就不再需要。 */
internal fun JsAny.wipe() = jsWipe(this)

private fun jsWipe(array: JsAny): Unit = js("array.fill(0)")

private fun jsNewUint8Array(size: Int): JsAny = js("new Uint8Array(size)")

private fun jsSetByte(
    array: JsAny,
    index: Int,
    value: Int,
): Unit = js("array[index] = value")

private fun jsGetByte(
    array: JsAny,
    index: Int,
): Int = js("array[index]")

private fun jsLength(array: JsAny): Int = js("array.length")

internal fun jsRandomBytes(size: Int): JsAny = js("globalThis.crypto.getRandomValues(new Uint8Array(size))")
