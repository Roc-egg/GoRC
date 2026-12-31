package com.go.rc.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.ui.theme.GoRcTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 设置里的“无人值守”（ADR-046）：几种状态都画得出来，状态行上的“打开”点得到。设了 GORC_UNATTENDED_SHOT 时存一张图。 */
@OptIn(ExperimentalComposeUiApi::class)
class UnattendedSectionTest {
    private val changes = mutableListOf<AppSettings>()

    private fun controls(
        passwordSet: Boolean,
        blocked: Boolean = false,
        failed: Boolean = false,
    ) = UnattendedControls(passwordSet, blocked, onSetPassword = {
        true
    }, onRemovePassword = { true }, canKeepAwake = true, keepAwakeFailed = failed)

    @Test
    fun drawsEveryStateAndFixesWithOneClick() {
        val scene =
            ImageComposeScene(WIDTH, HEIGHT, Density(2f)) {
                GoRcTheme(darkTheme = System.getenv("GORC_UNATTENDED_DARK") != null) {
                    Column(
                        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(20.dp),
                        Arrangement.spacedBy(18.dp),
                    ) {
                        // 最上面这份差一步：电脑会睡眠。
                        UnattendedSection(
                            controls(passwordSet = true),
                            AppSettings(),
                            changes::add,
                            autostart = null,
                            canKeepRunning = true,
                        )
                        UnattendedSection(
                            controls(passwordSet = true),
                            AppSettings(keepAwake = true),
                            {},
                            autostart = null,
                            canKeepRunning = true,
                        )
                        UnattendedSection(
                            controls(passwordSet = false, blocked = true),
                            AppSettings(),
                            {},
                            autostart = null,
                            canKeepRunning = true,
                        )
                        UnattendedSection(
                            controls(true, failed = true),
                            AppSettings(keepAwake = true),
                            {},
                            autostart = null,
                            canKeepRunning = true,
                        )
                    }
                }
            }
        try {
            // 资源（字体、图标）异步读取，多画几帧。
            var time = 0L
            repeat(20) {
                scene.render(time)
                time += 16_000_000
                Thread.sleep(10)
            }
            System
                .getenv(
                    "GORC_UNATTENDED_SHOT",
                )?.let { File(it).writeBytes(scene.render(time).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
            for (y in 0 until HEIGHT / 5 step 12) {
                val at = Offset(WIDTH - 100f, y.toFloat())
                scene.sendPointerEvent(PointerEventType.Move, at)
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
            }
            assertTrue(changes.isNotEmpty(), "开关或状态行点得到")
            assertEquals(true, changes.last().keepAwake)
        } finally {
            scene.close()
        }
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 2000
    }
}
