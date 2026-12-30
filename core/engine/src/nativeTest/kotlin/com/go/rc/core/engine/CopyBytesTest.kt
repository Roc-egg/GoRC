package com.go.rc.core.engine

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

@OptIn(ExperimentalForeignApi::class)
class CopyBytesTest {
    /** 收文件的每个字节都从这里过。逐字节搬的时候，调试版在手机上每秒只有 2 MB。 */
    @Test
    fun copiesWholeBlocks() =
        memScoped {
            val source = allocArray<UByteVar>(BLOCK)
            for (index in 0 until BLOCK) source[index] = (index * 31).toUByte()
            assertContentEquals(ByteArray(BLOCK) { (it * 31).toByte() }, source.copyBytes(BLOCK))
            assertContentEquals(ByteArray(0), source.copyBytes(0))
            // 256 MB：整块复制远远用不了一秒，留足余量；逐字节要几十秒。
            val elapsed = measureTime { repeat(16_384) { source.copyBytes(BLOCK) } }
            assertTrue(elapsed < 5.seconds, "用了 $elapsed")
        }

    private companion object {
        const val BLOCK = 16 * 1024
    }
}
