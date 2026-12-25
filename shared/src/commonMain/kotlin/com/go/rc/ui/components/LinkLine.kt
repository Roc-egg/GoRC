package com.go.rc.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.go.rc.ui.theme.GoRcColors

/** 连接的四个阶段：查找设备、验证身份、等待接受、建立加密连接（docs/01 §7.2）。 */
internal const val LINK_STAGES = 4

/**
 * 两张卡片之间的连线：[stage] 为已经走到的阶段（0 为没有在连接，[LINK_STAGES] + 1 为已连上），线上每个阶段一个点，
 * 走到哪里亮到哪里（竖线只有一个点）。两端的圆点各压住卡片边缘一半，所以画布要比间隔长出两个半径（[LinkEnd]）。
 * 只是进度文字的图形版，读屏软件读旁边的文字。
 */
@Composable
internal fun LinkLine(
    stage: Int,
    vertical: Boolean,
    modifier: Modifier = Modifier,
) {
    val progress by animateFloatAsState(stage / (LINK_STAGES + 1f), tween(durationMillis = 420))
    val scheme = MaterialTheme.colorScheme
    val track = lerp(scheme.outlineVariant, GoRcColors.DawnBlue, 0.22f)
    Canvas(modifier) {
        val inset = LinkEnd.toPx()
        val start = if (vertical) Offset(size.width / 2, inset) else Offset(inset, size.height / 2)
        val end = if (vertical) Offset(size.width / 2, size.height - inset) else Offset(size.width - inset, size.height / 2)
        val brush = Brush.linearGradient(listOf(GoRcColors.DawnViolet, GoRcColors.DawnPink), start, end)

        fun at(fraction: Float) = Offset(start.x + (end.x - start.x) * fraction, start.y + (end.y - start.y) * fraction)
        drawLine(track, start, end, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
        if (progress > 0f) drawLine(brush, start, at(progress), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
        // 竖线太短，四个点会挤成一串，只在中间留一个。
        val marks = if (vertical) listOf(0.5f) else List(LINK_STAGES) { (it + 1) / (LINK_STAGES + 1f) }
        for (fraction in marks) {
            val reached = progress >= fraction - 0.02f
            val radius = if (!vertical && fraction == stage / (LINK_STAGES + 1f)) 5.dp.toPx() else 3.6.dp.toPx()
            if (reached) {
                drawCircle(brush, radius, at(fraction))
            } else {
                drawCircle(track, radius, at(fraction))
                drawCircle(scheme.background, radius - 1.6.dp.toPx(), at(fraction))
            }
        }
        for ((center, color) in listOf(start to GoRcColors.DawnViolet, end to GoRcColors.DawnPink)) {
            drawCircle(scheme.surface, inset, center)
            drawCircle(color, inset - 3.dp.toPx(), center)
        }
    }
}

/** 连线两端圆点的半径。 */
internal val LinkEnd = 9.dp
