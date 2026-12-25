package com.go.rc.ui.controlled

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.go.rc.PrivacyBackground
import com.go.rc.ui.components.drawGoRcMark
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient

/**
 * 隐私屏的样子（docs/01 §8.4）。尺寸都按宽度的比例算：设置里的小预览与盖在屏幕上的是同一个组件，看到的就是实际效果。
 * 选了图片但还没有图时按“晨曦”显示。
 */
@Composable
internal fun PrivacyCoverContent(
    background: PrivacyBackground,
    image: ImageBitmap?,
    text: String,
    modifier: Modifier = Modifier,
) {
    val picture = image.takeIf { background == PrivacyBackground.IMAGE }
    val base =
        if (background == PrivacyBackground.BLACK) {
            Modifier.background(Color.Black)
        } else {
            Modifier.heroGradient(HeroGradient.CARD, RectangleShape)
        }
    BoxWithConstraints(modifier = modifier.then(base), contentAlignment = Alignment.Center) {
        val unit = maxWidth / 100
        if (picture != null) {
            Image(picture, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // 照片可能很亮：压暗一层，白字才看得清。没有文字时保持原样。
            if (text.isNotBlank()) Box(Modifier.fillMaxSize().background(PictureScrim))
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(unit * 3f),
        ) {
            if (picture == null) Canvas(Modifier.size(unit * 9f)) { drawGoRcMark(Color.White) }
            if (text.isNotBlank()) {
                val density = LocalDensity.current
                Text(
                    text,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = with(density) { (unit * 3.4f).toSp() },
                    lineHeight = with(density) { (unit * 5f).toSp() },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = unit * 76f),
                )
            }
        }
    }
}

private val PictureScrim = Brush.verticalGradient(listOf(Color(0x4D060C1C), Color(0x9E060C1C)))
