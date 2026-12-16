package com.go.rc.core.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HandleGuardTest {
    @Test
    fun closeReleasesImmediatelyWhenIdle() {
        var released = 0
        val guard = HandleGuard { released++ }
        assertEquals(42, guard.use { 42 })
        assertEquals(0, released, "使用结束但未关闭时不应释放")
        guard.close()
        assertEquals(1, released)
        guard.close()
        assertEquals(1, released, "重复关闭不应重复释放")
    }

    @Test
    fun closeDuringUseDefersReleaseToLastCaller() {
        var released = 0
        val guard = HandleGuard { released++ }
        guard.use {
            guard.use {
                guard.close()
                assertEquals(0, released, "还有在途调用时不应释放句柄")
            }
            assertEquals(0, released, "外层调用仍在进行，不应释放")
        }
        assertEquals(1, released, "最后一个在途调用结束时释放")
    }

    @Test
    fun useAfterCloseFails() {
        val guard = HandleGuard {}
        guard.close()
        assertFailsWith<IllegalStateException> { guard.use { } }
    }

    @Test
    fun exceptionInUseStillReleasesReference() {
        var released = 0
        val guard = HandleGuard { released++ }
        assertFailsWith<IllegalArgumentException> { guard.use { throw IllegalArgumentException("失败") } }
        guard.close()
        assertEquals(1, released, "抛异常的调用也要归还引用")
    }
}
