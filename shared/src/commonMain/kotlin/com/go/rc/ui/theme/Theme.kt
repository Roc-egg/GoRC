package com.go.rc.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.go.rc.core.model.ConnectionPath
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.geist_medium
import gorc.shared.generated.resources.geist_regular
import org.jetbrains.compose.resources.Font

/** 与深浅色无关的品牌色（docs/01-product-design.md §9.3）。 */
object GoRcColors {
    /** “晨曦”渐变的五个取色点，从深蓝经紫、粉到橙。品牌主色是 [DawnBlue]。 */
    val DawnDeep = Color(0xFF2237CC)
    val DawnBlue = Color(0xFF3054F2)
    val DawnViolet = Color(0xFF7650EE)
    val DawnPink = Color(0xFFD65BB4)
    val DawnPeach = Color(0xFFFF9D72)

    /** 远程画面背后的底色，与视频黑边一致。 */
    val RemoteCanvas = Color(0xFF000000)

    /** 压在远程画面或别的窗口之上的浮层：不随深浅色变化，任何画面上都看得清。 */
    val Hud = Color(0xF2171B26)
    val OnHud = Color(0xFFF1F4FB)
    val OnHudMuted = Color(0xFFAEB8D0)
    val HudDanger = Color(0xFFFF9A90)
    val HudGood = Color(0xFF6FDCA8)
    val HudWarning = Color(0xFFF5C26B)

    /** 浮层上“断开”按钮的底色。 */
    val Danger = Color(0xFFD43A31)
}

/** Material 配色里没有的角色（docs/01 §9.3），随深浅色变化。 */
@Immutable
class GoRcPalette internal constructor(
    val dark: Boolean,
    /** 已连上、在线，以及局域网链路。 */
    val lan: Color,
    val p2p: Color,
    /** 中继：可用但延迟更高，用琥珀色提示。 */
    val relay: Color,
    /** 分段选择器里选中的那一格。 */
    val selected: Color,
    /** 页面顶部两侧淡淡的渐变色晕的不透明度（左、右）。 */
    internal val washStart: Float,
    internal val washEnd: Float,
) {
    fun of(path: ConnectionPath): Color =
        when (path) {
            ConnectionPath.LAN_DIRECT -> lan
            ConnectionPath.P2P -> p2p
            ConnectionPath.RELAY -> relay
        }
}

private val LightPalette =
    GoRcPalette(
        dark = false,
        lan = Color(0xFF0B8450),
        p2p = Color(0xFF0A7A90),
        relay = Color(0xFFA05A00),
        selected = Color(0xFFFFFFFF),
        washStart = 0.13f,
        washEnd = 0.13f,
    )

private val DarkPalette =
    GoRcPalette(
        dark = true,
        lan = Color(0xFF4FD394),
        p2p = Color(0xFF54C8DA),
        relay = Color(0xFFF0B057),
        selected = Color(0xFF3B4256),
        washStart = 0.22f,
        washEnd = 0.12f,
    )

private val LightColors =
    lightColorScheme(
        primary = GoRcColors.DawnBlue,
        onPrimary = Color.White,
        primaryContainer = Color(0xFFEAEEFE),
        onPrimaryContainer = GoRcColors.DawnBlue,
        secondary = GoRcColors.DawnViolet,
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFEAEEFE),
        onSecondaryContainer = Color(0xFF141B2D),
        tertiary = LightPalette.relay,
        background = Color(0xFFF4F6FB),
        onBackground = Color(0xFF141B2D),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF141B2D),
        surfaceVariant = Color(0xFFF0F3F9),
        onSurfaceVariant = Color(0xFF5B667F),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFFFFFFF),
        surfaceContainerHigh = Color(0xFFFFFFFF),
        surfaceContainerHighest = Color(0xFFF0F3F9),
        outline = Color(0xFF8A94AB),
        outlineVariant = Color(0xFFE4E9F2),
        error = Color(0xFFC8322B),
        onError = Color.White,
        errorContainer = Color(0xFFFDEBE9),
        onErrorContainer = Color(0xFFC8322B),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFFA2B2F9),
        onPrimary = Color(0xFF14224F),
        primaryContainer = Color(0xFF202C5D),
        onPrimaryContainer = Color(0xFFA2B2F9),
        secondary = Color(0xFFC0AEF8),
        onSecondary = Color(0xFF2A1A66),
        secondaryContainer = Color(0xFF202C5D),
        onSecondaryContainer = Color(0xFFEEF1F8),
        tertiary = DarkPalette.relay,
        background = Color(0xFF0F1219),
        onBackground = Color(0xFFEEF1F8),
        surface = Color(0xFF1A1E29),
        onSurface = Color(0xFFEEF1F8),
        surfaceVariant = Color(0xFF252A38),
        onSurfaceVariant = Color(0xFFA0A9BF),
        surfaceContainerLow = Color(0xFF1A1E29),
        surfaceContainer = Color(0xFF1F2431),
        surfaceContainerHigh = Color(0xFF1F2431),
        surfaceContainerHighest = Color(0xFF252A38),
        outline = Color(0xFF6E7891),
        outlineVariant = Color(0xFF2A3040),
        error = Color(0xFFFF8A80),
        onError = Color(0xFF4A0E0A),
        errorContainer = Color(0xFF3A2023),
        onErrorContainer = Color(0xFFFF8A80),
    )

private val LocalPalette = staticCompositionLocalOf { LightPalette }
private val LocalNumbers = staticCompositionLocalOf<FontFamily> { FontFamily.Default }

/** 取当前主题里 Material 之外的部分，用法与 `MaterialTheme` 相同。 */
object GoRcTheme {
    val palette: GoRcPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalPalette.current

    /**
     * 设备码、地址、延迟等数字的字体（docs/01 §9.6）。只含基本拉丁字符：文字里有中文时不要用它，
     * 否则 Web 端会为缺的字去在线下载字体（docs/02 §3.6）。
     */
    val numbers: FontFamily
        @Composable
        @ReadOnlyComposable
        get() = LocalNumbers.current
}

/**
 * Go远程主题。[darkTheme] 默认跟随系统。[fontFamily] 为 null 时用系统字体；Web 没有系统字体可用，传入随应用打包的
 * 中文字体（docs/02 §3.6）。
 */
@Composable
fun GoRcTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    fontFamily: FontFamily? = null,
    content: @Composable () -> Unit,
) {
    val numbers = FontFamily(Font(Res.font.geist_regular), Font(Res.font.geist_medium, FontWeight.Medium))
    CompositionLocalProvider(
        LocalPalette provides if (darkTheme) DarkPalette else LightPalette,
        LocalNumbers provides numbers,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = goRcTypography(fontFamily),
            // 下拉菜单用的是 extraSmall，默认只有 4dp，与其他控件不协调（docs/01 §9.6）。
            shapes = Shapes(extraSmall = RoundedCornerShape(16.dp), small = RoundedCornerShape(16.dp)),
        ) {
            // 页面底色不用 Surface 画，默认的文字颜色要自己给，否则深色主题下是黑字。
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
        }
    }
}

/**
 * 字号（docs/01 §9.6）。字距一律为 0：Material 的默认字距按拉丁字母调的，中文会显得松散。
 * [family] 为 null 时用系统字体。
 */
private fun goRcTypography(family: FontFamily?): Typography {
    fun style(
        size: Double,
        lineHeight: Double,
        weight: FontWeight = FontWeight.Normal,
    ) = TextStyle(
        fontFamily = family,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        letterSpacing = 0.sp,
    )
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = family, letterSpacing = 0.sp),
        displayMedium = base.displayMedium.copy(fontFamily = family, letterSpacing = 0.sp),
        displaySmall = base.displaySmall.copy(fontFamily = family, letterSpacing = 0.sp),
        headlineLarge = base.headlineLarge.copy(fontFamily = family, letterSpacing = 0.sp),
        headlineMedium = base.headlineMedium.copy(fontFamily = family, letterSpacing = 0.sp),
        headlineSmall = base.headlineSmall.copy(fontFamily = family, letterSpacing = 0.sp),
        titleLarge = style(21.0, 28.0, FontWeight.SemiBold),
        titleMedium = style(17.0, 24.0, FontWeight.SemiBold),
        titleSmall = style(15.0, 21.0, FontWeight.SemiBold),
        bodyLarge = style(15.0, 21.0),
        bodyMedium = style(14.0, 20.0),
        bodySmall = style(12.5, 18.0),
        labelLarge = style(14.0, 20.0, FontWeight.Medium),
        labelMedium = style(12.5, 17.0, FontWeight.Medium),
        labelSmall = style(11.5, 15.0, FontWeight.Medium),
    )
}
