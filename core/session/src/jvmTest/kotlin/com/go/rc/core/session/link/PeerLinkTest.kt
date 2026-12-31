package com.go.rc.core.session.link

import com.go.rc.core.media.AssumedNetwork
import com.go.rc.core.media.QualityController
import com.go.rc.core.media.QualityRequest
import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.protocol.CaptureStateKind
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.InputObstacle
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.protocol.realtime.RealtimeFrame
import com.go.rc.core.rtc.AudioOutput
import com.go.rc.core.rtc.AudioSourceKind
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.CursorSample
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.NetworkState
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoSenderConfig
import com.go.rc.core.rtc.VideoSenderState
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.VideoStartResult
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.realTimeHandshakeTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 主路径（ADR-023 P1/P2）在一个进程里走一遍：握手 → 经 Sealed 交换 SDP 与候选 → WebRTC 建链 → DTLS 指纹核对 →
 * 被控端推合成画面 → 主控端解码 → 主控端切换画质、被控端按档位调整推流并回报（gorc-control）→ 主控端发键鼠、被控端收到（P3）
 * → 双向同步剪贴板文本（gorc-aux）→ 主控端声明自己绘制光标后收到被控端的光标位置与形状（gorc-cursor、gorc-aux）。
 * 只绑 127.0.0.1（本机 TUN 代理会让主机候选互不相通），不需要屏幕录制权限。
 */
class PeerLinkTest {
    @Test
    fun linkConnectsOverSealedSignalingAndDeliversVideo() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val requested = setOf(SessionPermission.CONTROL_INPUT, SessionPermission.CLIPBOARD)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, requested)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!

            val injector = RecordingInjector()
            val cursorReader = FakeCursorReader()
            // 会话开始前就在剪贴板里的内容不同步（可能是密码）。
            val controllerClipboard = FakeClipboard("会话前主控端复制的")
            val controlledClipboard = FakeClipboard("会话前被控端复制的")
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    injector,
                    local = LocalCapabilities(DevicePlatform.MACOS),
                    clipboard = controlledClipboard,
                    cursorReader = cursorReader,
                )
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    // 桌面主控：只在操控时绘制光标，这个会话授予了 control。
                    local = LocalCapabilities(DevicePlatform.WINDOWS, 60, CursorDrawing.WHILE_CONTROLLING),
                    clipboard = controllerClipboard,
                )
            // 控制通道打开前设置的画质偏好在打开时发出（只保留最后一次）。
            controllerLink.setQuality(QualityMode.ORIGINAL, FrameRateLimit.DEFAULT, CodecPreference.AUTO)
            controllerLink.setQuality(QualityMode.SMOOTH, 30, CodecPreference.AUTO)

            val connected = withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            withTimeout(15_000) { controlledLink.state.first { it is LinkState.Connected } }
            assertTrue(assertIs<LinkState.Connected>(connected).path in setOf(null, ConnectionPath.LAN_DIRECT))

            when (controlledLink.capture.value) {
                // 有视频实现的平台：主控端应解出画面；被控端按“流畅、30 fps”调整推流并回报编码参数。
                CaptureStatus.STREAMING -> {
                    withTimeout(10_000) {
                        while (controllerLink.peer.videoStats().framesDecoded == 0L) delay(50)
                    }
                    val reported = withTimeout(10_000) { controllerLink.remoteVideo.first { it != null } }!!
                    assertEquals(VideoCodec.H264, reported.codec)
                    assertEquals(30, reported.fps)
                    assertEquals(1920 to 1080, reported.width to reported.height)
                    withTimeout(5_000) { while (controlledLink.peer.videoSenderState()?.fps != 30) delay(20) }
                    assertNull(controlledLink.remoteVideo.value, "被控端不接收 video-state")
                    // 被控端在控制通道打开时报告采集状态（capture-state），主控端据此决定画面区显示画面还是原因。
                    assertEquals(CaptureStateKind.STREAMING, withTimeout(5_000) { controllerLink.remoteCapture.first { it != null } })
                    assertNull(controlledLink.remoteCapture.value, "被控端不接收 capture-state")
                    // 被控端每秒报告推流情况（stream-stats），本机解码器的情况直接问引擎。
                    val stream = withTimeout(5_000) { controllerLink.remoteStats.first { it != null && it.encodedFps > 0 } }!!
                    assertTrue(stream.encodedFps in 1..60 && stream.encodeMicros!! in 1..1_000_000, "推流情况 $stream")
                    assertTrue(!stream.encoder.isNullOrEmpty(), "说得出编码器的名称")
                    assertNull(controlledLink.remoteStats.value, "被控端不接收 stream-stats")
                    val details = controllerLink.peer.videoDetails()
                    assertTrue(details.decoder != null && details.bytesReceived > 0 && details.encoder == null, "解码情况 $details")
                    // 延迟统计（docs/04 §11）：时钟对齐完成后有往返与端到端延迟；同一进程里两端时钟相同，偏差约为 0。
                    val latency =
                        withTimeout(10_000) {
                            while (controllerLink.latency()?.endToEndP50Millis ==
                                null
                            ) {
                                delay(100)
                            }
                            controllerLink.latency()!!
                        }
                    assertTrue(latency.roundTripMillis in 0.0..1_000.0, "往返 $latency")
                    assertTrue(
                        latency.endToEndP50Millis!! in 0.0..2_000.0 && latency.endToEndP95Millis!! >= latency.endToEndP50Millis!!,
                        "延迟 $latency",
                    )
                    assertNull(controlledLink.latency(), "被控端没有延迟统计")
                    // 带宽估计（docs/04 §4）：主控端逐包回反馈，被控端据此估计；本机回环上不应低于起始值太多。
                    val network = withTimeout(5_000) { awaitNetwork(controlledLink) }
                    assertTrue(network.availableKbps > 5_000 && network.lossRate < 0.05, "带宽估计 $network")
                    assertNull(controllerLink.peer.networkState(), "主控端不估计带宽")
                }

                CaptureStatus.UNSUPPORTED -> {
                    println("本平台还没有视频实现，只验证建链")
                }

                else -> {
                    fail("合成画面不需要权限，采集状态不应是 ${controlledLink.capture.value}")
                }
            }

            // 输入（P3）：会话授予了 control，主控端的键鼠经 gorc-input 到达被控端的注入器。
            assertEquals(InputStatus.READY, controlledLink.inputStatus.value)
            val input = assertNotNull(controllerLink.input)
            input.pointerButton(PointerButton.LEFT, pressed = true, x = 100, y = 200)
            input.key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            input.key(usage = 0x04, pressed = false, repeat = false, modifiers = 0)
            withTimeout(5_000) { while (injector.events.size < 3) delay(20) }
            assertEquals(
                listOf("pointer 100,200 1", "key 4 true 0", "key 4 false 0"),
                injector.events.filterNot { it.startsWith("display") }.take(3),
            )
            // 会话开始时输入映射回到主显示器。
            assertEquals("display 0", injector.events.first())

            // 系统悄悄丢弃注入的键鼠时（Windows 上管理员权限的窗口在最前面），主控端知道原因，恢复后也知道。
            assertEquals(InputObstacle.NONE, controllerLink.remoteObstacle.value)
            injector.obstacle = InputObstacle.ELEVATED_WINDOW
            withTimeout(5_000) { controllerLink.remoteObstacle.first { it == InputObstacle.ELEVATED_WINDOW } }
            injector.obstacle = InputObstacle.NONE
            withTimeout(5_000) { controllerLink.remoteObstacle.first { it == InputObstacle.NONE } }

            // 多显示器（docs/04 §7）：主控端收到被控端的显示器列表；选中后被控端把输入映射到同一块并回报。
            // 合成画面不随显示器变化，这里验证的是列表、选择与回报的流程。
            val localDisplays = engine.displays()
            if (localDisplays.isNotEmpty()) {
                val list = withTimeout(5_000) { controllerLink.remoteDisplays.first { it != null } }!!
                assertEquals(localDisplays.size, list.displays.size)
                assertEquals(localDisplays.indexOfFirst { it.primary }.coerceAtLeast(0), list.active)
                val target = localDisplays.last()
                controllerLink.selectDisplay(localDisplays.lastIndex)
                withTimeout(5_000) { while ("display ${target.id}" !in injector.events) delay(20) }
                withTimeout(5_000) { controllerLink.remoteDisplays.first { it?.active == localDisplays.lastIndex } }
                controllerLink.selectDisplay(99) // 不存在的序号被忽略
            } else {
                println("本机没有可枚举的显示器，跳过多显示器流程")
            }

            // 剪贴板（gorc-aux）：双向同步会话中新复制的文本，写入对方后不会再被弹回来。
            controllerClipboard.current = "主控端复制的 😀"
            withTimeout(5_000) { while (controlledClipboard.written.isEmpty()) delay(20) }
            val longText = "被控端复制的长文本".repeat(4_000) // 超过一块（16 KiB）
            controlledClipboard.current = longText
            withTimeout(5_000) { while (controllerClipboard.written.isEmpty()) delay(20) }
            delay(1_200) // 再等两轮轮询，确认没有回弹
            assertEquals(listOf("主控端复制的 😀"), controlledClipboard.written.toList())
            assertEquals(listOf(longText), controllerClipboard.written.toList())

            // 光标（docs/04 §7）：形状经 gorc-aux 到达并按编号缓存，位置经 gorc-cursor 跟随变化；被控端没有远端光标。
            val cursor = withTimeout(5_000) { controllerLink.remoteCursor.first { it?.shape != null } }!!
            assertEquals(1000 to 2000, cursor.x to cursor.y)
            assertEquals(FakeCursorReader.SHAPE_ID, cursor.shape?.id)
            assertEquals(listOf(2, 1, 1, 0), cursor.shape!!.let { listOf(it.width, it.height, it.hotX, it.hotY) })
            cursorReader.sample = CursorSample(false, 3000, 4000, FakeCursorReader.SHAPE_ID)
            withTimeout(5_000) { controllerLink.remoteCursor.first { it?.x == 3000 && it.visible.not() } }
            assertNull(controlledLink.remoteCursor.value)

            session.close()
            assertEquals(CloseReason.REMOTE_HANGUP, withTimeout(5_000) { controlled.ended.first { it != null } })
            withTimeout(5_000) { controllerLink.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
            // 会话结束时抬起仍按着的按钮（左键还按着）。
            assertTrue("releaseAll" in injector.events)
        }

    /** 图片剪贴板（ADR-043）在真实的连接上走一遍：双向、内容一字不差、不弹回，发图片时键盘照常。 */
    @Test
    fun clipboardImagesCrossTheRealLink() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val requested = setOf(SessionPermission.CONTROL_INPUT, SessionPermission.CLIPBOARD)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, requested)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val injector = RecordingInjector()
            val here = PictureClipboard()
            val there = PictureClipboard()
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    injector,
                    local = LocalCapabilities(DevicePlatform.MACOS),
                    clipboard = there,
                    cursorReader = FakeCursorReader(),
                )
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    local = LocalCapabilities(DevicePlatform.WINDOWS, cursor = CursorDrawing.ALWAYS),
                    clipboard = here,
                )
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            withTimeout(15_000) { controllerLink.remoteCursor.first { it?.shape != null } }

            val sent = PictureClipboard.picture(6_000_000, seed = 1)
            here.copy(sent)
            withTimeout(10_000) { while (!here.wasRead) delay(5) }
            val input = assertNotNull(controllerLink.input)
            input.key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            input.key(usage = 0x04, pressed = false, repeat = false, modifiers = 0)
            withTimeout(2_000) { while (injector.events.count { it.startsWith("key") } < 2) delay(5) }
            withTimeout(20_000) { while (there.written.isEmpty()) delay(20) }
            assertTrue(there.written.single() == sent, "图片一字不差")

            val back = PictureClipboard.picture(900_000, seed = 2)
            there.copy(back)
            withTimeout(20_000) { while (here.written.isEmpty()) delay(20) }
            assertTrue(here.written.single() == back)
            delay(1_200) // 再等两轮轮询，确认没有回弹
            assertEquals(1 to 1, here.written.size to there.written.size)
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 复制粘贴文件（ADR-044）在真实的连接上走一遍：本机复制、在画面里按粘贴；再从对方那里拿一份回来。 */
    @Test
    fun filesAreCopiedAndPastedAcrossTheRealLink() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            // 有 file 而没有 view 就是只传文件的会话（ADR-042）。
            val requested =
                setOf(
                    SessionPermission.VIEW_SCREEN,
                    SessionPermission.CONTROL_INPUT,
                    SessionPermission.CLIPBOARD,
                    SessionPermission.FILE_TRANSFER,
                )
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, requested)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val injector = RecordingInjector()
            val here = PictureClipboard()
            val there = PictureClipboard()
            val report = Random(3).nextBytes(3_000_000)
            val hereStore = FileTransfersTest.MemoryStore().withClipboard().apply { put("报告.docx", report) }
            val thereStore = FileTransfersTest.MemoryStore().withClipboard().apply { put("照片.jpg", report.copyOf(40_000)) }
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    injector,
                    local = LocalCapabilities(DevicePlatform.WINDOWS),
                    clipboard = there,
                    cursorReader = FakeCursorReader(),
                    fileStore = thereStore,
                )
            here.copy(ClipboardContent.Files(listOf("/桌面/报告.docx"))) // 会话前复制的也算
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    local = LocalCapabilities(DevicePlatform.MACOS),
                    clipboard = here,
                    fileStore = hereStore,
                )
            assertNull(controlledLink.clipboardFiles, "只有主控端能发起")
            val clipboard = assertNotNull(controllerLink.clipboardFiles)
            val input = withTimeout(15_000) { controllerLink.remoteStats.first { it != null }.let { controllerLink.input } }!!
            val paste = PasteShortcut(meta = session.peer.platform == DevicePlatform.MACOS)
            input.key(paste.modifier, pressed = true, repeat = false, modifiers = paste.mask)
            input.key(PasteShortcut.KEY_V, pressed = true, repeat = false, modifiers = paste.mask)
            input.key(PasteShortcut.KEY_V, pressed = false, repeat = false, modifiers = paste.mask)
            input.key(paste.modifier, pressed = false, repeat = false, modifiers = 0)
            withTimeout(20_000) { clipboard.card.first { it?.stage == ClipboardStage.PASTED } }
            assertEquals(listOf("${FileTransfersTest.STAGING}/报告.docx"), assertIs<ClipboardContent.Files>(there.written.single()).paths)
            assertTrue(thereStore.published["报告.docx"].contentEquals(report))
            withTimeout(5_000) { while (injector.events.count { it.startsWith("key") } < 6) delay(10) }
            assertEquals(
                listOf("key ${paste.modifier} true ${paste.mask}", "key ${paste.modifier} false 0") +
                    listOf(
                        "key ${paste.modifier} true ${paste.mask}",
                        "key ${PasteShortcut.KEY_V} true ${paste.mask}",
                        "key ${PasteShortcut.KEY_V} false ${paste.mask}",
                        "key ${paste.modifier} false 0",
                    ),
                injector.events.filter { it.startsWith("key") },
                "第一次的 V 没有发过去，放好以后替用户按了一次完整的粘贴",
            )

            there.copy(ClipboardContent.Files(listOf("/对方/照片.jpg")))
            val offered = withTimeout(10_000) { clipboard.card.first { it?.stage == ClipboardStage.OFFERED } }!!
            assertEquals(listOf<Any?>("照片.jpg", 1, 40_000L), listOf(offered.name, offered.items, offered.totalBytes))
            assertTrue(here.written.isEmpty())
            clipboard.fetch()
            withTimeout(10_000) { clipboard.card.first { it?.stage == ClipboardStage.FETCHED } }
            assertEquals(listOf("${FileTransfersTest.STAGING}/照片.jpg"), assertIs<ClipboardContent.Files>(here.written.single()).paths)
            delay(1_200) // 两轮轮询：各自写进剪贴板的不当成新复制的
            assertEquals(ClipboardStage.FETCHED, clipboard.card.value?.stage)
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 声音（ADR-045）在真实的连接上走一遍：主控端要了才采集，静音就停，断线重连后接着放。用合成的音源，不出声。 */
    @Test
    fun soundFollowsTheControllersWishAcrossReconnects() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val requested = setOf(SessionPermission.VIEW_SCREEN, SessionPermission.AUDIO)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, requested)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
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
                    cursorReader = FakeCursorReader(),
                    audioSource = AudioSourceKind.TONE,
                )
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    local = LocalCapabilities(DevicePlatform.WINDOWS),
                    audioOutput = AudioOutput.DISCARD,
                )
            assertNull(controllerLink.remoteAudio.value)
            controllerLink.setAudioOn(true) // 控制通道还没打开：打开后说
            withTimeout(15_000) { controllerLink.remoteAudio.first { it == AudioStateKind.PLAYING } }
            withTimeout(5_000) { while (controllerLink.peer.audioStats().peak < 0.4) delay(50) }
            assertEquals(AudioStateKind.PLAYING, controlledLink.sharingAudio.value)

            controllerLink.setAudioOn(false)
            withTimeout(5_000) { controllerLink.remoteAudio.first { it == AudioStateKind.OFF } }
            delay(300)
            val sent = controlledLink.peer.audioStats().packetsSent
            delay(300)
            assertEquals(sent, controlledLink.peer.audioStats().packetsSent, "静音以后不再采集、不再发")

            controllerLink.setAudioOn(true)
            withTimeout(5_000) { controllerLink.remoteAudio.first { it == AudioStateKind.PLAYING } }
            controlledLink.peer.close()
            withTimeout(30_000) { controllerLink.current.first { it.generation == 1 } }
            withTimeout(15_000) { while (controllerLink.peer.audioStats().peak < 0.4) delay(50) }
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    @Test
    fun clipboardIsNotSyncedWithoutPermission() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val controllerClipboard = FakeClipboard(null)
            val controlledClipboard = FakeClipboard(null)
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
                    clipboard = controlledClipboard,
                    cursorReader = FakeCursorReader(),
                )
            val controllerLink =
                PeerLink(
                    session,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    // 移动端那样总是绘制：没有剪贴板权限时光标形状也照样经 gorc-aux 到达。
                    local = LocalCapabilities(DevicePlatform.ANDROID, cursor = CursorDrawing.ALWAYS),
                    clipboard = controllerClipboard,
                )
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            withTimeout(15_000) { controlledLink.state.first { it is LinkState.Connected } }
            controllerClipboard.current = "不该过去"
            controlledClipboard.current = "也不该过来"
            delay(1_500)
            assertTrue(controlledClipboard.written.isEmpty() && controllerClipboard.written.isEmpty(), "没有授予 clipboard 时不应同步")
            withTimeout(5_000) { controllerLink.remoteCursor.first { it?.shape != null } }
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** Android 每次会话都要用户在系统弹窗里允许共享屏幕：允许之前主控端知道原因，允许之后不用重连就有画面。 */
    @Test
    fun captureStartsOnceTheUserAllowsIt() =
        realTimeHandshakeTest { env ->
            val real = rtcEngine() ?: return@realTimeHandshakeTest
            val engine = ConsentEngine(real)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val local = LocalCapabilities(DevicePlatform.ANDROID)
            val controlledLink = PeerLink(controlled, engine, emptyList(), LOOPBACK, env.scope, VideoSource.TEST_PATTERN, null, local)
            val controllerLink =
                PeerLink(session, real, emptyList(), LOOPBACK, env.scope, local = LocalCapabilities(DevicePlatform.WINDOWS))
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            assertEquals(
                CaptureStateKind.PERMISSION_REQUIRED,
                withTimeout(5_000) { controllerLink.remoteCapture.first { it != null } },
            )
            assertEquals(1, engine.requests, "只弹一次系统授权")

            engine.granted = true
            withTimeout(5_000) { controlledLink.capture.first { it != CaptureStatus.PERMISSION_REQUIRED } }
            if (controlledLink.capture.value == CaptureStatus.STREAMING) {
                withTimeout(5_000) { controllerLink.remoteCapture.first { it == CaptureStateKind.STREAMING } }
                withTimeout(10_000) { while (controllerLink.peer.videoStats().framesDecoded == 0L) delay(50) }
            } else {
                println("本平台还没有视频实现，只验证允许后会再试一次")
            }
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 被控端的显示器熄灭着，采集没能启动：主控端先知道原因，显示器亮起来后不用重连就有画面。 */
    @Test
    fun captureIsRetriedAfterItFailsToStart() =
        realTimeHandshakeTest { env ->
            val real = rtcEngine() ?: return@realTimeHandshakeTest
            val engine = ConsentEngine(real, refusal = VideoStartResult.FAILED)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val local = LocalCapabilities(DevicePlatform.MACOS)
            val controlledLink = PeerLink(controlled, engine, emptyList(), LOOPBACK, env.scope, VideoSource.TEST_PATTERN, null, local)
            val controllerLink =
                PeerLink(session, real, emptyList(), LOOPBACK, env.scope, local = LocalCapabilities(DevicePlatform.ANDROID))
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            assertEquals(CaptureStateKind.FAILED, withTimeout(5_000) { controllerLink.remoteCapture.first { it != null } })

            engine.granted = true
            withTimeout(10_000) { controlledLink.capture.first { it != CaptureStatus.FAILED } }
            if (controlledLink.capture.value == CaptureStatus.STREAMING) {
                withTimeout(5_000) { controllerLink.remoteCapture.first { it == CaptureStateKind.STREAMING } }
                withTimeout(10_000) { while (controllerLink.peer.videoStats().framesDecoded == 0L) delay(50) }
            } else {
                println("本平台还没有视频实现，只验证会再试一次")
            }
            assertEquals(0, engine.requests, "不是缺权限，不该弹系统授权")
            session.close()
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    /** 断线重连（ADR-025）：被控端这一代的 WebRTC 连接直接关掉，主控端在同一会话里重建第 1 代连接，画面与输入恢复。 */
    @Test
    fun mediaConnectionIsRebuiltAfterTheLinkDrops() =
        realTimeHandshakeTest { env ->
            val engine = rtcEngine() ?: return@realTimeHandshakeTest
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, setOf(SessionPermission.CONTROL_INPUT))).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            val injector = RecordingInjector()
            val controlledLink =
                PeerLink(
                    controlled,
                    engine,
                    emptyList(),
                    LOOPBACK,
                    env.scope,
                    VideoSource.TEST_PATTERN,
                    injector,
                    local = LocalCapabilities(DevicePlatform.MACOS),
                )
            val controllerLink =
                PeerLink(session, engine, emptyList(), LOOPBACK, env.scope, local = LocalCapabilities(DevicePlatform.WINDOWS))
            withTimeout(15_000) { controllerLink.state.first { it is LinkState.Connected } }
            withTimeout(15_000) { controlledLink.state.first { it is LinkState.Connected } }
            val firstPeer = controllerLink.current.value.peer

            // 不经会话层关掉被控端的连接：主控端只能从 WebRTC 状态发现对端没了。
            controlledLink.peer.close()
            val reconnecting = withTimeout(20_000) { controllerLink.state.first { it is LinkState.Reconnecting } }
            assertEquals(1, assertIs<LinkState.Reconnecting>(reconnecting).attempt)
            withTimeout(30_000) {
                controllerLink.state.first { it is LinkState.Connected && controllerLink.current.value.generation == 1 }
            }
            withTimeout(5_000) { controlledLink.state.first { it is LinkState.Connected } }
            assertEquals(1, controlledLink.current.value.generation)
            assertTrue(controllerLink.current.value.peer !== firstPeer, "换成了新的连接")

            if (controlledLink.capture.value == CaptureStatus.STREAMING) {
                withTimeout(10_000) { while (controllerLink.peer.videoStats().framesDecoded == 0L) delay(50) }
            }
            assertNotNull(controllerLink.input).key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            withTimeout(5_000) { while ("key 4 true 0" !in injector.events) delay(20) }

            session.close()
            withTimeout(5_000) { controllerLink.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { controlledLink.state.first { it == LinkState.Closed } }
        }

    @Test
    fun displayListMarksActiveDisplayAndKeepsKnownNames() {
        val main = DisplayDescriptor(1, 0, 0, 2880, 1800, 120, 200, primary = true, name = "内建显示器")
        val side = DisplayDescriptor(7, 1440, 0, 3840, 2160, 60, 150, primary = false, name = "DELL U2720Q")
        val onMain = displayListMessage(listOf(main, side), activeId = 0)
        assertEquals(0, onMain.active, "0 表示主显示器")
        assertEquals(listOf(0, 1), onMain.displays.map { it.index })
        assertEquals(1.5f, onMain.displays[1].scale)
        assertEquals(1, displayListMessage(listOf(main, side), activeId = 7).active)
        // 正在看的显示器不在列表里时不越界。
        assertEquals(0, displayListMessage(listOf(main), activeId = 7).active)
        // 这一次读名称超时（空名称）：沿用上次的名称，列表不算变化。
        val refreshed = mergeDisplayNames(listOf(main.copy(name = ""), side), listOf(main, side))
        assertEquals(listOf(main, side), refreshed)
    }

    @Test
    fun controlMessagesIgnoreGarbageAndUnknownTypes() {
        assertEquals(ControlMessage.SelectDisplay(1), decodeControlMessage("""{"type":"select-display","index":1,"future":true}"""))
        assertNull(decodeControlMessage("""{"type":"no-such-type"}"""))
        assertNull(decodeControlMessage("not json"))
        assertNull(decodeControlMessage("""{"type":"quality","mode":"auto"}"""))
    }

    @Test
    fun qualityRequestFollowsModeViewerRefreshAndPath() {
        val retina = VideoSenderState(2880, 1800, 120, 1920, 1200, 60, 12_000)
        val auto = ControlMessage.SetQuality(QualityMode.AUTO, FrameRateLimit.FOLLOW_DISPLAY, CodecPreference.AUTO)

        fun target(
            request: QualityRequest?,
            path: ConnectionPath,
        ) = QualityController().update(assertNotNull(request), AssumedNetwork.estimate(path), nowMillis = 0)
        // 跟随屏幕时帧率取被控端与主控端刷新率中较小的一个；还没有带宽估计时按链路类型假定。
        val lan = target(qualityRequest(auto, retina, viewerRefreshRate = 60, ConnectionPath.LAN_DIRECT), ConnectionPath.LAN_DIRECT)
        assertEquals(listOf(2880, 1800, 60, AssumedNetwork.LAN_KBPS * 9 / 10), listOf(lan.width, lan.height, lan.fps, lan.bitrateKbps))
        // 对端发来的负数帧率上限按默认值处理；公网按假定带宽降级。
        val hostile = auto.copy(maxFps = -5)
        val p2p = target(qualityRequest(hostile, retina, viewerRefreshRate = null, ConnectionPath.P2P), ConnectionPath.P2P)
        assertTrue(p2p.fps in 1..FrameRateLimit.DEFAULT && p2p.width < 2880, "公网应降级：$p2p")
        assertNull(qualityRequest(auto, retina.copy(sourceWidth = 0), 60, ConnectionPath.LAN_DIRECT))
    }

    @Test
    fun clockSyncKeepsTheFastestRoundTrip() {
        val sync = ClockSync()
        // 被控端时钟比本机快 1000 µs：t0 = 0，单程 100 µs，处理 10 µs。
        assertTrue(sync.add(ControlMessage.ClockPong(t0 = 0, t1 = 1_100, t2 = 1_110), t3 = 210))
        assertEquals(ClockSample(offsetMicros = 1_000, roundTripMicros = 200), sync.best)
        // 往返更慢的样本（排队、重传）不取代更快的。
        assertTrue(sync.add(ControlMessage.ClockPong(t0 = 1_000, t1 = 3_000, t2 = 3_010), t3 = 2_010))
        assertEquals(200, sync.best?.roundTripMicros)
        // 时间倒退的样本忽略。
        assertTrue(!sync.add(ControlMessage.ClockPong(t0 = 500, t1 = 10, t2 = 5), t3 = 600))
        assertTrue(!sync.add(ControlMessage.ClockPong(t0 = 500, t1 = 10, t2 = 20), t3 = 400))
    }

    @Test
    fun cursorShapesAreValidatedAndStalePositionsDropped() {
        val valid = FakeCursorReader().shapeBytes
        assertNotNull(CursorShape.decode(1, valid))
        assertNull(CursorShape.decode(1, valid.copyOf(valid.size - 1)), "长度与尺寸不符")
        assertNull(CursorShape.decode(1, byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0)), "宽度为 0")
        assertNull(CursorShape.decode(1, byteArrayOf(1, 1, 1, 0, 0, 0, 0, 0) + ByteArray(257 * 4)), "宽度超过 256")
        // 热点超出图像时收进图像内。
        val hot = byteArrayOf(1, 0, 1, 0, 9, 0, 9, 0) + ByteArray(4)
        assertEquals(0 to 0, CursorShape.decode(1, hot)!!.let { it.hotX to it.hotY })

        val tracker = RemoteCursorTracker()

        fun frame(
            sequence: Int,
            x: Int,
        ) = RealtimeFrame(sequence, 0, RealtimeEvent.CursorPosition(x, 0, true, 5))
        assertTrue(tracker.onFrame(frame(0xFFFF, 10)))
        assertTrue(tracker.onFrame(frame(0, 20)), "序号回绕后仍是新的")
        assertTrue(!tracker.onFrame(frame(0xFFFE, 30)), "乱序到达的旧位置丢弃")
        assertNull(tracker.current(2f)!!.shape, "形状还没到")
        assertTrue(tracker.onShape(5, valid), "正在用的形状到了要刷新")
        assertEquals(20, tracker.current(2f)!!.x)
        assertEquals(2f, tracker.current(2f)!!.scale)
    }

    @Test
    fun fingerprintParsingIsCaseAndWhitespaceInsensitive() {
        val sdp = "v=0\r\na=fingerprint:sha-256 AB:CD:EF\r\nm=application 9\r\na=fingerprint:SHA-256  ab:cd:ef\r\n"
        assertEquals(setOf("sha-256 ab:cd:ef"), sdpFingerprints(sdp))
        assertEquals("sha-256 ab:cd:ef", normalizeFingerprint(" sha-256 AB:CD:EF "))
        assertEquals(2, sdpFingerprints("a=fingerprint:sha-256 AA\na=fingerprint:sha-256 BB").size)
    }

    @Test
    fun pointerSequenceComparisonWrapsAround() {
        assertTrue(isNewer(1, 0))
        assertTrue(isNewer(0, 0xFFFF))
        assertTrue(!isNewer(5, 5))
        assertTrue(!isNewer(0xFFFF, 0))
    }

    @Test
    fun textSplitsOnCharacterBoundaries() {
        assertEquals(listOf("ab", "c"), splitUtf8("abc", 2))
        // 中文 3 字节、表情 4 字节（代理对不拆开）。
        assertEquals(listOf("中", "😀", "a"), splitUtf8("中😀a", 4))
        assertEquals(emptyList(), splitUtf8("", 4))
    }

    /** 内存剪贴板：测试改 [current] 模拟本机复制，[written] 记录从对方写入的内容。 */
    private class FakeClipboard(
        @Volatile var current: String?,
    ) : ClipboardAccess {
        val written: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun readText(): String? = current

        override fun writeText(text: String) {
            written += text
            current = text
        }
    }

    /** 放得下图片的内存剪贴板。 */
    private class PictureClipboard : ClipboardAccess {
        val written: MutableList<ClipboardContent> = Collections.synchronizedList(mutableListOf())

        @Volatile var wasRead = false

        @Volatile private var current: ClipboardContent? = null

        @Volatile private var changes = 1L

        override val acceptsImages get() = true
        override val acceptsFiles get() = true

        override fun changeCount() = changes

        override fun readText(): String? = null

        override fun writeText(text: String) = Unit

        override fun read() = current?.also { wasRead = true }

        override fun write(content: ClipboardContent): Boolean {
            written += content
            copy(content)
            return true
        }

        fun copy(content: ClipboardContent) {
            current = content
            changes += 1
        }

        companion object {
            /** 只有文件头是真的，其余是噪点。 */
            fun picture(
                size: Int,
                seed: Int,
            ): ClipboardContent {
                val head =
                    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52) +
                        byteArrayOf(0, 0, 0x0F, 0, 0, 0, 0x08, 0x70) // 3840 × 2160
                return ClipboardContent.ofImage(head + Random(seed).nextBytes(size - head.size))!!
            }
        }
    }

    /** 假光标：固定一个 2×1 的形状，位置由测试改 [sample]。 */
    private class FakeCursorReader : CursorReader {
        @Volatile var sample = CursorSample(true, 1000, 2000, SHAPE_ID)
        val shapeBytes = byteArrayOf(2, 0, 1, 0, 1, 0, 0, 0) + ByteArray(2 * 1 * 4) { 0x40 }

        override fun state(displayId: Long) = sample

        override fun shape(shapeId: Long) = if (shapeId == SHAPE_ID) shapeBytes else null

        companion object {
            const val SHAPE_ID = 0xCAFEBABEL
        }
    }
}

/** 用户允许之前不能推流的引擎，其余照常。 */
private class ConsentEngine(
    private val real: RtcEngine,
    private val refusal: VideoStartResult = VideoStartResult.PERMISSION_DENIED,
) : RtcEngine by real {
    @Volatile
    var granted = false

    @Volatile
    var requests = 0

    override fun screenCapturePermission(request: Boolean): Boolean {
        if (request) requests += 1
        return granted
    }

    override fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer = ConsentPeer(real.createPeer(config, listener))

    private inner class ConsentPeer(
        private val peer: RtcPeer,
    ) : RtcPeer by peer {
        override fun startVideoSender(config: VideoSenderConfig): VideoStartResult = if (granted) peer.startVideoSender(config) else refusal
    }
}

private suspend fun awaitNetwork(link: PeerLink): NetworkState {
    while (true) {
        link.peer.networkState()?.let { return it }
        delay(50)
    }
}

internal const val LOOPBACK = "127.0.0.1"

internal fun rtcEngine(): RtcEngine? {
    val path = System.getProperty("gorc.engine.library").orEmpty()
    if (path.isNotEmpty() && File(path).isFile) return platformRtcEngine()
    if (System.getProperty("gorc.engine.required").toBoolean()) fail("要求运行引擎测试，但找不到 $path")
    println("跳过主路径测试：本机未构建引擎（$path）")
    return null
}

/** 记录注入事件的假注入器：测试不弹系统授权、不动真实键鼠。回调来自引擎线程，用同步列表。 */
internal class RecordingInjector : InputInjector {
    val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun hasPermission(request: Boolean) = true

    override fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ) = events.add("pointer $x,$y $buttons")

    override fun wheel(
        deltaX: Int,
        deltaY: Int,
    ) = events.add("wheel $deltaX,$deltaY")

    override fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ) = events.add("key $usage $pressed $modifiers")

    override fun text(text: String) = events.add("text")

    override fun releaseAll() {
        events.add("releaseAll")
    }

    override fun setDisplay(displayId: Long) = events.add("display $displayId")

    @Volatile
    var obstacle = InputObstacle.NONE

    override fun obstacle() = obstacle
}
