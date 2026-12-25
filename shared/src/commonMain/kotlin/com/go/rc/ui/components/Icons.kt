package com.go.rc.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.ic_globe
import gorc.shared.generated.resources.ic_laptop
import gorc.shared.generated.resources.ic_monitor
import gorc.shared.generated.resources.ic_phone
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import kotlin.math.PI
import kotlin.math.atan2

/** 线性图标。旁边已有文字时 [contentDescription] 传 null，避免读屏软件念两遍。 */
@Composable
internal fun LineIcon(
    icon: DrawableResource,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = LocalContentColor.current,
) {
    Icon(painterResource(icon), contentDescription, modifier.size(size), tint)
}

internal val DevicePlatform?.icon: DrawableResource
    get() =
        when (this) {
            DevicePlatform.MACOS -> Res.drawable.ic_laptop
            DevicePlatform.ANDROID, DevicePlatform.IOS, DevicePlatform.HARMONY_OS -> Res.drawable.ic_phone
            DevicePlatform.WEB -> Res.drawable.ic_globe
            DevicePlatform.WINDOWS, DevicePlatform.LINUX, null -> Res.drawable.ic_monitor
        }

/** 设备图标底色取渐变上的一段，同一台设备总是同一段颜色。 */
private val TileColors =
    listOf(
        GoRcColors.DawnBlue to GoRcColors.DawnViolet,
        GoRcColors.DawnViolet to GoRcColors.DawnPink,
        GoRcColors.DawnPeach to GoRcColors.DawnPink,
        GoRcColors.DawnDeep to GoRcColors.DawnBlue,
        GoRcColors.DawnPink to GoRcColors.DawnPeach,
        GoRcColors.DawnViolet to GoRcColors.DawnBlue,
    )

/** 设备图标。[lit]：就在局域网里、马上能连的设备用实色渐变，其余用淡色。[seed] 决定取哪一段颜色。 */
@Composable
internal fun DeviceTile(
    platform: DevicePlatform?,
    seed: String,
    lit: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    // 不用 String.hashCode 的低位直接取模：设备码这类只差几位的字串容易撞到一起。
    val (from, to) = remember(seed) { TileColors[(seed.fold(7) { hash, c -> (hash * 31 + c.code) and 0x7FFFFFFF } / 7) % TileColors.size] }
    val surface = MaterialTheme.colorScheme.surface
    val dark = GoRcTheme.palette.dark
    val background =
        if (lit) {
            Brush.linearGradient(listOf(from, to))
        } else {
            lerp(surface, from, if (dark) 0.26f else 0.15f).let { Brush.linearGradient(listOf(it, it)) }
        }
    val tint = if (lit) Color.White else lerp(MaterialTheme.colorScheme.onSurface, from, if (dark) 0.42f else 0.6f)
    Box(
        modifier = modifier.size(size).background(background, RoundedCornerShape(size * 0.32f)),
        contentAlignment = Alignment.Center,
    ) {
        LineIcon(platform.icon, contentDescription = null, size = size * 0.48f, tint = tint)
    }
}

/**
 * 链路符号：局域网是直线，P2P 是弧线，中继中间有一个菱形（服务器）。形状本身就能区分，不只靠颜色（docs/05 §4）；
 * 旁边都有文字，不再单独朗读。
 */
@Composable
internal fun PathMark(
    path: ConnectionPath,
    modifier: Modifier = Modifier,
    color: Color = GoRcTheme.palette.of(path),
) {
    Canvas(modifier.size(32.dp, 12.dp)) {
        val stroke = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round)
        val radius = 2.4.dp.toPx()
        val y = if (path == ConnectionPath.P2P) size.height * 0.78f else size.height / 2
        val start = Offset(radius, y)
        val end = Offset(size.width - radius, y)
        val center = size.width / 2
        when (path) {
            ConnectionPath.LAN_DIRECT -> {
                drawLine(color, start, end, stroke.width)
            }

            ConnectionPath.P2P -> {
                val arc =
                    Path().apply {
                        moveTo(start.x, start.y)
                        cubicTo(size.width * 0.28f, size.height * 0.02f, size.width * 0.72f, size.height * 0.02f, end.x, end.y)
                    }
                drawPath(arc, color, style = stroke)
            }

            ConnectionPath.RELAY -> {
                val half = 3.6.dp.toPx()
                drawLine(color, start, Offset(center - half, y), stroke.width)
                drawLine(color, Offset(center + half, y), end, stroke.width)
                val diamond =
                    Path().apply {
                        moveTo(center, y - half)
                        lineTo(center + half, y)
                        lineTo(center, y + half)
                        lineTo(center - half, y)
                        close()
                    }
                drawPath(diamond, color, style = stroke)
            }
        }
        drawCircle(color, radius, start)
        drawCircle(color, radius, end)
    }
}

/** 应用图标（docs/01 §9.2）。图形参数与 design/branding/export-icons.py 一致，画布 52×52。 */
@Composable
internal fun GoRcLogo(
    modifier: Modifier = Modifier,
    size: Dp = 26.dp,
) {
    Canvas(modifier.size(size)) {
        val unit = this.size.width / 52f
        val brush =
            Brush.linearGradient(
                0f to GoRcColors.DawnBlue,
                0.55f to GoRcColors.DawnViolet,
                1f to GoRcColors.DawnPink,
                start = Offset(0f, this.size.height * 0.1f),
                end = Offset(this.size.width, this.size.height),
            )
        drawRoundRect(brush, cornerRadius = CornerRadius(13f * unit))
        drawGoRcMark(Color.White)
    }
}

/** 图标里的一笔 G，铺满画布；与 [GoRcLogo]、design/branding/export-icons.py 用同一组参数。 */
internal fun DrawScope.drawGoRcMark(color: Color) {
    val unit = size.width / 52f
    val center = Offset(26f * unit, 26f * unit)
    val radius = 12.6f * unit
    val begin = atan2(17.6 - 26.0, 35.4 - 26.0) * 180 / PI
    val mark =
        Path().apply {
            arcTo(Rect(center - Offset(radius, radius), Size(radius * 2, radius * 2)), begin.toFloat(), -(360 + begin).toFloat(), true)
            lineTo(28f * unit, 26f * unit)
        }
    drawPath(mark, color, style = Stroke(5f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawCircle(color, 5.3f * unit, Offset(26.5f * unit, 26f * unit))
}
