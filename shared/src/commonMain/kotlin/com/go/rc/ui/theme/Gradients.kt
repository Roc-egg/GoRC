package com.go.rc.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 按角度铺满整块区域的线性渐变，与设计稿的 CSS 写法一致：[degrees] 为 90 时从左到右，180 时从上到下，
 * 起止点落在区域的角上，区域变宽变高时方向不变。
 */
private class AngledGradient(
    private val degrees: Double,
    private vararg val stops: Pair<Float, Color>,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val radians = degrees * PI / 180
        val direction = Offset(sin(radians).toFloat(), -cos(radians).toFloat())
        val half = direction * ((abs(size.width * direction.x) + abs(size.height * direction.y)) / 2)
        val center = Offset(size.width / 2, size.height / 2)
        return LinearGradientShader(center - half, center + half, stops.map { it.second }, stops.map { it.first })
    }
}

/** 主按钮、选中项的渐变：蓝到紫，末端略带一点粉。整段上白字的对比度都在 4.5:1 以上。 */
val AccentGradient: Brush =
    AngledGradient(
        100.0,
        0.10f to GoRcColors.DawnBlue,
        0.74f to GoRcColors.DawnViolet,
        1f to lerp(GoRcColors.DawnViolet, GoRcColors.DawnPink, 0.30f),
    )

/** 输入框描边：蓝到粉。 */
val FieldGradient: Brush = AngledGradient(100.0, 0f to GoRcColors.DawnBlue, 1f to GoRcColors.DawnPink)

/** 大块渐变的铺法。亮的粉、橙只出现在没有文字的角落，白字压着的地方都是蓝和紫。 */
enum class HeroGradient {
    /** 宽屏首页左侧的“本机”卡片：与 [PEER] 是同一片渐变的左半边。 */
    LOCAL,

    /** 宽屏首页右侧的“对方”卡片，连上时从左边漫过来。 */
    PEER,

    /** 单独一张卡片（手机首页、确认窗口的抬头、正在建立连接的会话页）：亮部在右上角。 */
    CARD,

    /** 横贯页面的一整条（浏览器首页）：亮部在右侧。 */
    BANNER,
}

/** 首页两张卡片之间的间隔；[HeroGradient.LOCAL] 与 [HeroGradient.PEER] 按它拼成连续的一片。 */
val HeroGap: Dp = 116.dp

/** 椭圆色晕：[stop] 处完全透明；坐标与半径都是整片区域的比例。 */
private class Glow(
    val color: Color,
    val x: Float,
    val y: Float,
    val radiusX: Float,
    val radiusY: Float,
    val stop: Float = 1f,
)

/** 从底到顶依次画：先铺线性渐变，再叠色晕。 */
private class Mesh(
    val base: AngledGradient,
    vararg val glows: Glow,
)

private val SplitMesh =
    Mesh(
        AngledGradient(97.0, 0.08f to GoRcColors.DawnBlue, 0.42f to GoRcColors.DawnViolet, 0.86f to GoRcColors.DawnPink),
        Glow(GoRcColors.DawnDeep, -0.04f, 1.14f, 0.30f, 1.00f, 0.76f),
        Glow(GoRcColors.DawnBlue, 0.62f, -0.06f, 0.32f, 1.05f),
        Glow(GoRcColors.DawnPeach, 1.02f, 1.10f, 0.40f, 1.20f, 0.78f),
        Glow(GoRcColors.DawnPink, 0.46f, 0.94f, 0.150f, 1.28f),
        Glow(GoRcColors.DawnPeach, 0.45f, 1.08f, 0.12f, 0.74f),
    )

private val CardMesh =
    Mesh(
        AngledGradient(120.0, 0.20f to GoRcColors.DawnBlue, 1f to GoRcColors.DawnViolet),
        Glow(GoRcColors.DawnDeep, -0.06f, 1.12f, 0.50f, 0.90f, 0.78f),
        Glow(GoRcColors.DawnPink, 1.06f, -0.06f, 0.74f, 1.04f),
        Glow(GoRcColors.DawnPeach, 1.04f, -0.10f, 0.46f, 0.62f),
    )

private val BannerMesh =
    Mesh(
        AngledGradient(97.0, 0.12f to GoRcColors.DawnBlue, 0.46f to GoRcColors.DawnViolet, 0.92f to GoRcColors.DawnPink),
        Glow(GoRcColors.DawnDeep, -0.04f, 1.14f, 0.34f, 1.00f, 0.76f),
        Glow(GoRcColors.DawnPink, 0.76f, -0.20f, 0.40f, 1.30f, 0.80f),
        Glow(GoRcColors.DawnPeach, 1.02f, 1.10f, 0.34f, 1.20f, 0.82f),
    )

private fun DrawScope.drawGlow(
    glow: Glow,
    field: Size,
) {
    val radius = glow.radiusX * field.width
    if (radius <= 0f || field.height <= 0f) return
    val center = Offset(glow.x * field.width, glow.y * field.height)
    // 椭圆由圆在纵向缩放得到：各平台的径向渐变都只支持圆。
    scale(scaleX = 1f, scaleY = glow.radiusY * field.height / radius, pivot = center) {
        drawCircle(
            brush = Brush.radialGradient(0f to glow.color, glow.stop to glow.color.copy(alpha = 0f), center = center, radius = radius),
            radius = radius,
            center = center,
        )
    }
}

/** 铺一块大渐变并按 [shape] 裁切。只用静态的线性、径向渐变，不需要模糊，六端的效果与开销都一样。 */
fun Modifier.heroGradient(
    kind: HeroGradient,
    shape: Shape,
): Modifier =
    clip(shape).drawWithCache {
        val mesh =
            when (kind) {
                HeroGradient.LOCAL, HeroGradient.PEER -> SplitMesh
                HeroGradient.CARD -> CardMesh
                HeroGradient.BANNER -> BannerMesh
            }
        val gap = HeroGap.toPx()
        val split = kind == HeroGradient.LOCAL || kind == HeroGradient.PEER
        val field = if (split) Size(size.width * 2 + gap, size.height) else size
        val origin = if (kind == HeroGradient.PEER) Offset(-(size.width + gap), 0f) else Offset.Zero
        val base = mesh.base.createShader(field)
        // 着色器按整片区域算，画到偏移后的位置上，两张卡片才拼得起来。
        val brush =
            object : ShaderBrush() {
                override fun createShader(size: Size): Shader = base
            }
        onDrawBehind {
            translate(origin.x, origin.y) {
                drawRect(brush, size = field)
                mesh.glows.forEach { drawGlow(it, field) }
            }
        }
    }

/** 页面底色：背景色上，顶部左右两侧各有一团很淡的渐变色晕。 */
fun Modifier.pageWash(): Modifier =
    composed {
        val background = MaterialTheme.colorScheme.background
        val palette = GoRcTheme.palette
        clipToBounds().drawWithCache {
            val height = WashHeight.toPx() / size.height.coerceAtLeast(1f)
            val start = Glow(GoRcColors.DawnBlue.copy(alpha = palette.washStart), 0.10f, 0f, 0.52f, height)
            val end = Glow(GoRcColors.DawnPeach.copy(alpha = palette.washEnd), 0.96f, 0f, 0.48f, height)
            onDrawBehind {
                drawRect(background)
                drawGlow(start, size)
                drawGlow(end, size)
            }
        }
    }

private val WashHeight = 330.dp
