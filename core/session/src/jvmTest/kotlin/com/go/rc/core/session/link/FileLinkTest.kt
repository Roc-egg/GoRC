package com.go.rc.core.session.link

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.realTimeHandshakeTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** 文件传输走真实的引擎与 SCTP（docs/03 §9.5）：传的同时有画面，中途断线后接着传。 */
class FileLinkTest {
    @Test
    fun largeFileSurvivesAReconnectWithoutStarvingTheSession() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val requested = setOf(SessionPermission.VIEW_SCREEN, SessionPermission.CONTROL_INPUT, SessionPermission.FILE_TRANSFER)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, requested)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val sink = HashingStore()
            val file = GeneratedFile(FILE_BYTES)
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    RecordingInjector(),
                    local = LocalCapabilities(DevicePlatform.MACOS),
                    fileStore = sink,
                )
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    local = LocalCapabilities(DevicePlatform.WINDOWS),
                    fileStore = HashingStore(file),
                )
            val files = assertNotNull(controllerLink.files)
            withTimeout(15_000) { files.available.first { it } }
            val began = TimeSource.Monotonic.markNow()
            files.send("/本机", listOf(file.path), "/对方")

            withTimeout(20_000) { files.transfers.first { list -> list.any { it.doneBytes > FILE_BYTES / 4 } } }
            val roundTrip = controllerLink.latency()?.roundTripMillis
            println(
                "传到四分之一用了 ${began.elapsedNow()}，此时控制通道往返 $roundTrip ms，速度 ${files.transfers.value
                    .single()
                    .bytesPerSecond / 1_000_000} MB/s",
            )
            controlledLink.peer.close()
            withTimeout(30_000) { files.transfers.first { it.single().state == FileTransferState.INTERRUPTED } }
            val readBefore = file.bytesRead

            val done = withTimeout(60_000) { files.transfers.first { it.single().finished } }.single()
            assertEquals(FileTransferState.DONE, done.state)
            assertEquals(file.digest(), sink.digest())
            assertEquals(1, controllerLink.current.value.generation)
            assertTrue(file.bytesRead - readBefore < FILE_BYTES, "续传没有从头再读一遍：$readBefore → ${file.bytesRead}")
            println("全部传完用了 ${began.elapsedNow()}（含断线重连）")
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 只传文件的会话：被控端不采集屏幕，文件照样传得过去（ADR-042）。 */
    @Test
    fun aFileSessionNeverCapturesTheScreen() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, SessionPermission.FILES_ONLY)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val local = LocalCapabilities(DevicePlatform.MACOS)
            val sink = HashingStore()
            val file = GeneratedFile(3_000_000)
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    null,
                    local,
                    fileStore = sink,
                )
            val controllerLink = PeerLink(session, engine, emptyList(), LOOPBACK, env.scope, local = local, fileStore = HashingStore(file))
            val files = assertNotNull(controllerLink.files)
            withTimeout(15_000) { files.available.first { it } }
            files.send("/本机", listOf(file.path), "/对方")
            val done = withTimeout(30_000) { files.transfers.first { list -> list.any { it.finished } } }.single()
            assertEquals(FileTransferState.DONE, done.state)
            assertEquals(file.digest(), sink.digest())
            assertEquals(CaptureStatus.NOT_STARTED, controlledLink.capture.value)
            assertNull(controllerLink.remoteDisplays.value)
            assertNull(controllerLink.remoteCapture.value)
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 被控端没有授予 file：主控端看不到入口，被控端也不收这条通道。 */
    @Test
    fun filesAreUnavailableWithoutPermission() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, setOf(SessionPermission.CONTROL_INPUT))).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val local = LocalCapabilities(DevicePlatform.MACOS)
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    null,
                    local,
                    fileStore = HashingStore(),
                )
            val controllerLink = PeerLink(session, engine, emptyList(), LOOPBACK, env.scope, local = local, fileStore = HashingStore())
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            delay(500)
            assertNull(controllerLink.files)
            assertNull(controlledLink.files)
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    private class GeneratedFile(
        override val size: Long,
    ) : OutgoingFile {
        override val path = "大文件.bin"
        private val block = Random(7).nextBytes(BLOCK)

        @Volatile
        var bytesRead = 0L

        override suspend fun read(
            offset: Long,
            length: Int,
        ): ByteArray {
            bytesRead += length
            return ByteArray(length) { at(offset + it) }
        }

        /** 每一段都不一样，错位、重复、漏掉都会让摘要对不上。 */
        private fun at(position: Long): Byte = (block[(position % BLOCK).toInt()] + position / BLOCK).toByte()

        fun digest(): String {
            val digest = MessageDigest.getInstance("SHA-256")
            var offset = 0L
            while (offset < size) {
                val length = minOf(1L shl 20, size - offset).toInt()
                digest.update(ByteArray(length) { at(offset + it) })
                offset += length
            }
            return digest.digest().toHexString()
        }

        override suspend fun close() = Unit
    }

    private class HashingStore(
        private val file: OutgoingFile? = null,
    ) : FileStore {
        private val digest = MessageDigest.getInstance("SHA-256")

        fun digest(): String = digest.digest().toHexString()

        override suspend fun places() = emptyList<FilePlace>()

        override suspend fun list(
            path: String,
            name: String?,
        ) = FolderListing(path, null, emptyList())

        override suspend fun createFolder(
            path: String,
            name: String,
        ) = name

        override suspend fun open(
            path: String,
            names: List<String>,
        ) = listOfNotNull(file)

        override suspend fun receive(
            into: String,
            totalBytes: Long,
        ) = object : FileInbox {
            override suspend fun create(
                path: List<String>,
                modified: Long?,
            ) = object : FileSink {
                override suspend fun write(bytes: ByteArray) = digest.update(bytes)

                override suspend fun close() = Unit
            }

            override suspend fun createFolder(path: List<String>) = Unit

            override suspend fun publish(root: String) = root

            override suspend fun close() = Unit
        }
    }

    private companion object {
        const val FILE_BYTES = 200_000_000L
        const val BLOCK = 65_521
    }
}
