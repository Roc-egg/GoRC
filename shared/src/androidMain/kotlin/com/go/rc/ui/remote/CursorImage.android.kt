package com.go.rc.ui.remote

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.go.rc.core.session.link.CursorShape

// Bitmap.createBitmap 接收非预乘的 ARGB，先把预乘 RGBA 还原。
internal actual fun cursorImageBitmap(shape: CursorShape): ImageBitmap {
    val pixels = shape.pixels
    val colors =
        IntArray(shape.width * shape.height) { i ->
            val a = pixels[i * 4 + 3].toInt() and 0xFF
            if (a == 0) {
                0
            } else {
                val r = ((pixels[i * 4].toInt() and 0xFF) * 255 / a).coerceAtMost(255)
                val g = ((pixels[i * 4 + 1].toInt() and 0xFF) * 255 / a).coerceAtMost(255)
                val b = ((pixels[i * 4 + 2].toInt() and 0xFF) * 255 / a).coerceAtMost(255)
                (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    return Bitmap.createBitmap(colors, shape.width, shape.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
