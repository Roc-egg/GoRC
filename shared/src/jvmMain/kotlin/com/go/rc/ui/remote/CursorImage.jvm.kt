package com.go.rc.ui.remote

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.go.rc.core.session.link.CursorShape
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

// Skia 直接接收预乘的 RGBA（与 docs/03 §9.4 的形状对象相同的像素格式），不用转换。
internal actual fun cursorImageBitmap(shape: CursorShape): ImageBitmap {
    val bitmap = Bitmap()
    val info = ImageInfo(shape.width, shape.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    bitmap.installPixels(info, shape.pixels, shape.width * 4)
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
