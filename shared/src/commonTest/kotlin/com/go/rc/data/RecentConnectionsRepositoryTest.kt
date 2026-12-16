package com.go.rc.data

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DeviceId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecentConnectionsRepositoryTest {
    private val documents = FakeDocumentStore()

    private fun repository() = RecentConnectionsRepository(documents, logSink = null)

    private fun deviceId(index: Int): DeviceId {
        val body = (10_000_000 + index).toString()
        return DeviceId.fromBody(body)
    }

    private fun connection(
        index: Int,
        time: Long = index.toLong(),
        path: ConnectionPath = ConnectionPath.P2P,
    ) = RecentConnection(name = "设备 $index", deviceId = deviceId(index), lastPath = path, lastConnectedAtMillis = time)

    @Test
    fun emptyByDefault() =
        runTest {
            assertTrue(repository().load().isEmpty())
        }

    @Test
    fun recordPutsNewestFirstAndDeduplicatesByDevice() =
        runTest {
            val repository = repository()
            repository.record(connection(1, time = 100))
            repository.record(connection(2, time = 200))
            repository.record(connection(1, time = 300, path = ConnectionPath.LAN_DIRECT))
            val list = repository().load()
            assertEquals(listOf(deviceId(1), deviceId(2)), list.map { it.deviceId })
            assertEquals(ConnectionPath.LAN_DIRECT, list.first().lastPath)
        }

    @Test
    fun keepsAtMostFiftyEntries() =
        runTest {
            val repository = repository()
            repeat(60) { repository.record(connection(it)) }
            val list = repository().load()
            assertEquals(RecentConnectionsRepository.MAX_ENTRIES, list.size)
            assertEquals(deviceId(59), list.first().deviceId)
            assertEquals(deviceId(10), list.last().deviceId)
        }

    @Test
    fun removeDropsTheDevice() =
        runTest {
            val repository = repository()
            repository.record(connection(1))
            repository.record(connection(2))
            assertEquals(listOf(deviceId(2)), repository.remove(deviceId(1)).map { it.deviceId })
        }
}
