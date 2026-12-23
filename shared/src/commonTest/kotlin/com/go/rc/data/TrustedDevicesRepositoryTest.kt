package com.go.rc.data

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.storage.DocumentStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrustedDevicesRepositoryTest {
    private val documents = FakeDocumentStore()
    private val deviceId = DeviceId.fromBody("12345678")

    private fun repository(store: DocumentStore = documents) = TrustedDevicesRepository(store, logSink = null)

    private fun host(
        key: String,
        time: Long = 1,
        deviceId: DeviceId? = null,
        lanAddress: String? = null,
    ) = TrustedHost(key, "fp-$key", "设备 $key", DevicePlatform.ANDROID, deviceId, lanAddress, time)

    private val controller =
        TrustedController(
            publicKey = "k1",
            name = "客厅 Mac",
            platform = DevicePlatform.MACOS,
            reviewed = SessionPermission.ATTENDED_DEFAULT,
            granted = setOf(SessionPermission.VIEW_SCREEN),
            lastConnectedAtMillis = 5,
        )

    @Test
    fun trustSurvivesRestartAndCanBeRevoked() =
        runTest {
            assertTrue(repository().rememberController(controller))
            assertTrue(repository().rememberHost(host("h1")))
            val reopened = repository()
            assertEquals(controller, reopened.controller("k1"), "重启后仍然信任")
            assertNull(reopened.controller("h1"), "信任是单向的：对方信任本机，不等于本机信任对方")

            assertTrue(reopened.removeController("k1"))
            assertNull(repository().controller("k1"))
            assertEquals(listOf("h1"), repository().load().hosts.map { it.publicKey })
        }

    /** 一次直连、一次经服务器：两次各知道一半的地址，都要留着。 */
    @Test
    fun hostKeepsAddressesFromEarlierConnections() =
        runTest {
            val repository = repository()
            repository.rememberHost(host("h1", time = 1, lanAddress = "192.168.1.20"))
            repository.rememberHost(host("h2", time = 2))
            repository.rememberHost(host("h1", time = 3, deviceId = deviceId))
            assertEquals(
                listOf(host("h1", time = 3, deviceId = deviceId, lanAddress = "192.168.1.20"), host("h2", time = 2)),
                repository.load().hosts,
            )
            // 同一设备码换了公钥：对方重置过身份，旧公钥再也连不上。
            repository.rememberHost(host("h3", time = 4, deviceId = deviceId))
            assertEquals(listOf("h3", "h2"), repository.load().hosts.map { it.publicKey })
        }

    @Test
    fun failedSaveDoesNotGrantTrust() =
        runTest {
            val broken =
                object : DocumentStore {
                    override suspend fun read(key: String): String? = null

                    override suspend fun write(
                        key: String,
                        value: String,
                    ): Unit = throw IllegalStateException("磁盘已满")

                    override suspend fun delete(key: String) = Unit
                }
            val repository = repository(broken)
            assertFalse(repository.rememberController(controller))
            assertNull(repository.controller("k1"), "没能保存就不算信任，免得重启后双方不一致")
        }

    @Test
    fun corruptedDocumentTrustsNobody() =
        runTest {
            documents.documents[TrustedDevicesRepository.KEY] = "{\"version\":1,\"data\":{\"controllers\":[{\"publicKey\":1"
            assertEquals(TrustedDevices(), repository().load())
        }
}
