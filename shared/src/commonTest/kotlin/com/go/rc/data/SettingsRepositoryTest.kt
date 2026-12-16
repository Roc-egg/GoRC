package com.go.rc.data

import com.go.rc.AppSettings
import com.go.rc.core.log.LogLevel
import com.go.rc.core.log.LogRecord
import com.go.rc.core.model.QualityMode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryTest {
    private val documents = FakeDocumentStore()
    private val secrets = FakeSecretStore()
    private val logs = mutableListOf<LogRecord>()

    private fun repository() = SettingsRepository(documents, secrets, logSink = { logs += it })

    @Test
    fun settingsRoundTripAndCredentialStaysOutOfJson() =
        runTest {
            val settings =
                AppSettings(
                    qualityMode = QualityMode.ORIGINAL,
                    relayServer = "turn:relay.example.com:3478",
                    relayUsername = "gorc",
                    relayCredential = "中继密码-不可落盘",
                )
            val repository = repository()
            repository.load()
            repository.save(settings)

            val json = documents.documents.getValue(SettingsRepository.SETTINGS_KEY)
            assertFalse("中继密码" in json, "中继密码不得写进设置 JSON")
            assertFalse("relayCredential" in json)
            assertEquals("中继密码-不可落盘", secrets.entries.getValue(SettingsRepository.RELAY_CREDENTIAL).decodeToString())
            assertEquals(settings, repository().load())
        }

    @Test
    fun clearingCredentialDeletesSecret() =
        runTest {
            val repository = repository()
            repository.load()
            repository.save(AppSettings(relayCredential = "x"))
            repository.save(AppSettings(relayCredential = ""))
            assertNull(secrets.entries[SettingsRepository.RELAY_CREDENTIAL])
        }

    @Test
    fun unchangedSettingsAreNotRewritten() =
        runTest {
            val repository = repository()
            val loaded = repository.load()
            repository.save(loaded)
            assertEquals(0, documents.writes)
            repository.save(loaded.copy(lanOnly = true))
            repository.save(loaded.copy(lanOnly = true))
            assertEquals(1, documents.writes)
        }

    @Test
    fun credentialOnlyChangeDoesNotRewriteDocument() =
        runTest {
            val repository = repository()
            repository.load()
            repository.save(AppSettings(relayCredential = "新密码"))
            assertEquals(0, documents.writes)
            assertTrue(SettingsRepository.RELAY_CREDENTIAL in secrets.entries)
        }

    @Test
    fun unavailableSecretStoreKeepsSettingsWorking() =
        runTest {
            secrets.available = false
            val repository = repository()
            assertEquals(AppSettings(), repository.load())
            repository.save(AppSettings(lanOnly = true, relayCredential = "保存不了"))
            assertEquals(AppSettings(lanOnly = true), repository().load())
            assertTrue(logs.all { it.level == LogLevel.WARN })
            assertTrue(logs.none { "保存不了" in it.message || "保存不了" in it.throwable?.message.orEmpty() }, "日志不得包含密码")
            assertTrue(logs.isNotEmpty())
        }
}
