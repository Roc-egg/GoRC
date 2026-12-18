package com.go.rc.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

/** 品牌色与状态色（docs/01-product-design.md §9.3）。 */
object GoRcColors {
    /** 品牌主色“远程蓝”。 */
    val Brand = Color(0xFF2A62F0)

    /** 局域网直连：最好的链路。 */
    val PathLan = Color(0xFF16A34A)

    /** 公网 P2P。 */
    val PathP2p = Color(0xFF0E9F8E)

    /** 中继转发：可用但延迟更高，用琥珀色提示。 */
    val PathRelay = Color(0xFFF59E0B)

    /** 远程画面背后的底色，与视频黑边一致。 */
    val RemoteCanvas = Color(0xFF000000)
}

private val LightColors =
    lightColorScheme(
        primary = GoRcColors.Brand,
        onPrimary = Color.White,
        primaryContainer = Color(0xFFDCE3FF),
        onPrimaryContainer = Color(0xFF001550),
        secondary = Color(0xFF0E9F8E),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFC9F2EC),
        onSecondaryContainer = Color(0xFF00201C),
        tertiary = Color(0xFFB45309),
        background = Color(0xFFF7F8FC),
        onBackground = Color(0xFF1A1C22),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF1A1C22),
        surfaceVariant = Color(0xFFE8EBF3),
        onSurfaceVariant = Color(0xFF444852),
        outline = Color(0xFF757985),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFFB5C4FF),
        onPrimary = Color(0xFF00287A),
        primaryContainer = Color(0xFF1A47C2),
        onPrimaryContainer = Color(0xFFDCE3FF),
        secondary = Color(0xFF5FD4C3),
        onSecondary = Color(0xFF003731),
        secondaryContainer = Color(0xFF005048),
        onSecondaryContainer = Color(0xFFC9F2EC),
        tertiary = Color(0xFFFBBF24),
        background = Color(0xFF0F1115),
        onBackground = Color(0xFFE3E4EA),
        surface = Color(0xFF161A21),
        onSurface = Color(0xFFE3E4EA),
        surfaceVariant = Color(0xFF2A303B),
        onSurfaceVariant = Color(0xFFC4C6D0),
        outline = Color(0xFF8E909A),
    )

/**
 * Go远程主题：跟随系统深浅色。[fontFamily] 为 null 时用系统字体；Web 没有系统字体可用，传入随应用打包的中文字体
 * （docs/02 §3.6）。
 */
@Composable
fun GoRcTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    fontFamily: FontFamily? = null,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = fontFamily?.let { Typography().withFontFamily(it) } ?: Typography(),
        content = content,
    )
}

private fun Typography.withFontFamily(family: FontFamily): Typography =
    Typography(
        displayLarge = displayLarge.copy(fontFamily = family),
        displayMedium = displayMedium.copy(fontFamily = family),
        displaySmall = displaySmall.copy(fontFamily = family),
        headlineLarge = headlineLarge.copy(fontFamily = family),
        headlineMedium = headlineMedium.copy(fontFamily = family),
        headlineSmall = headlineSmall.copy(fontFamily = family),
        titleLarge = titleLarge.copy(fontFamily = family),
        titleMedium = titleMedium.copy(fontFamily = family),
        titleSmall = titleSmall.copy(fontFamily = family),
        bodyLarge = bodyLarge.copy(fontFamily = family),
        bodyMedium = bodyMedium.copy(fontFamily = family),
        bodySmall = bodySmall.copy(fontFamily = family),
        labelLarge = labelLarge.copy(fontFamily = family),
        labelMedium = labelMedium.copy(fontFamily = family),
        labelSmall = labelSmall.copy(fontFamily = family),
    )
