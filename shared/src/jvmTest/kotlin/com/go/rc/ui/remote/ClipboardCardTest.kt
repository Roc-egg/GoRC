package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.ClipboardCard
import com.go.rc.core.session.link.ClipboardStage
import com.go.rc.ui.theme.GoRcTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** 复制粘贴文件的卡片（ADR-044）：每一步都画得出来，按钮点得到。设了 GORC_CARD_SHOT 时把画面存到那个文件。 */
@OptIn(ExperimentalComposeUiApi::class)
class ClipboardCardTest {
    private var fetched = 0
    private var canceled = 0

    @Test
    fun everyStageIsDrawnAndButtonsWork() {
        val name = "2026 年度工作总结与下一阶段计划（终稿）.docx"
        val cards =
            listOf(
                ClipboardCard(ClipboardStage.SENDING, name, 1, totalBytes = 50_000_000, doneBytes = 31_000_000),
                ClipboardCard(ClipboardStage.OFFERED, "照片.jpg", 3, totalBytes = 50_000_000, incoming = true),
                ClipboardCard(ClipboardStage.FETCHING, "照片.jpg", 1, incoming = true),
                ClipboardCard(ClipboardStage.PASTED, "照片.jpg", 3, totalBytes = 50_000_000),
                ClipboardCard(ClipboardStage.PLACED, "照片.jpg", 3, totalBytes = 50_000_000),
                ClipboardCard(ClipboardStage.FETCHED, "照片.jpg", 3, incoming = true),
                ClipboardCard(ClipboardStage.FAILED, "照片.jpg", 3, reason = FileProblem.NO_SPACE),
            )
        val scene =
            ImageComposeScene(WIDTH, 1400, Density(2f)) {
                GoRcTheme(darkTheme = false) {
                    Column(Modifier.fillMaxSize().background(Color(0xFF4A9BD8)).padding(MARGIN.dp), Arrangement.spacedBy(12.dp)) {
                        cards.forEach { ClipboardCardView(it, onFetch = { fetched += 1 }, onCancel = { canceled += 1 }) }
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
            System.getenv("GORC_CARD_SHOT")?.let { File(it).writeBytes(scene.render(time).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
            // 按钮在右端；从上到下点过去，只有第一张、第二张和第三张有按钮。
            val x = (MARGIN + 320 - 30) * 2f
            for (y in 0 until 1400 step 24) {
                val at = Offset(x, y.toFloat())
                scene.sendPointerEvent(PointerEventType.Move, at)
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
            }
            assertEquals(true to true, (fetched > 0) to (canceled > 0), "拿到本机 $fetched 次，取消 $canceled 次")
        } finally {
            scene.close()
        }
    }

    private companion object {
        const val WIDTH = 720
        const val MARGIN = 20
    }
}
