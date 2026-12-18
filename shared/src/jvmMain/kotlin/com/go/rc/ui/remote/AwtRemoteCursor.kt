package com.go.rc.ui.remote

import com.go.rc.core.session.link.CursorShape
import java.awt.Component
import java.awt.Cursor
import java.awt.Image
import java.awt.Point
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 桌面主控端的远端光标（docs/04 §7 光标分离）：操控时把画面上本机指针的形状换成被控端当前的光标形状。
 * 本机指针就是远端指针（绝对坐标），位置不用等对方回传，没有跟手延迟；形状晚一个往返到达，感觉不到。
 *
 * 形状像素是被控端显示器的物理像素，先按那块显示器的缩放换算成逻辑尺寸（与对方屏幕上看到的大小一致），再按本机屏幕：
 * macOS 的光标图像以点为单位，用多分辨率图像给出 Retina 版本；Windows 直接用物理像素，画进系统要求的光标尺寸里不拉伸。
 * 只在事件线程上使用。
 */
internal class AwtRemoteCursor(
    private val component: Component,
) {
    private val cache = LinkedHashMap<CacheKey, Cursor>()
    private val blank: Cursor by lazy {
        Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "gorc-blank")
    }

    /** [visible] 为 false（对方隐藏了光标，如播放视频）时用透明光标；[shape] 还没收到时用本机默认光标。 */
    fun apply(
        shape: CursorShape?,
        visible: Boolean,
        scale: Float,
    ) {
        component.cursor =
            when {
                !visible -> blank
                shape == null -> Cursor.getDefaultCursor()
                else -> cursorFor(shape, scale)
            }
    }

    fun reset() {
        component.cursor = Cursor.getDefaultCursor()
    }

    private fun cursorFor(
        shape: CursorShape,
        scale: Float,
    ): Cursor {
        val localScale = component.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
        val key = CacheKey(shape.id, scale, localScale)
        cache[key]?.let { return it }
        val cursor = runCatching { create(shape, scale.toDouble(), localScale) }.getOrElse { Cursor.getDefaultCursor() }
        cache[key] = cursor
        if (cache.size > MAX_CACHED) cache.remove(cache.keys.first())
        return cursor
    }

    private fun create(
        shape: CursorShape,
        remoteScale: Double,
        localScale: Double,
    ): Cursor {
        val toolkit = Toolkit.getDefaultToolkit()
        val source = toImage(shape)
        val logicalWidth = max(1.0, shape.width / remoteScale)
        val logicalHeight = max(1.0, shape.height / remoteScale)
        val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")
        // macOS 的光标尺寸是点；Windows 是物理像素。
        val unit = if (mac) 1.0 else localScale
        val best = toolkit.getBestCursorSize((logicalWidth * unit).roundToInt(), (logicalHeight * unit).roundToInt())
        if (best.width <= 0 || best.height <= 0) return Cursor.getDefaultCursor() // 系统不支持自定义光标
        // 放进系统要求的尺寸里：太大时等比缩小，不拉伸变形；热点同比例换算。
        val fit = min(1.0, min(best.width / (logicalWidth * unit), best.height / (logicalHeight * unit)))
        val pixelsPerSource = unit * fit / remoteScale
        val base = render(source, best.width, best.height, pixelsPerSource)
        val image: Image =
            if (mac && localScale > 1.0) {
                val hiRes =
                    render(
                        source,
                        (best.width * localScale).roundToInt(),
                        (best.height * localScale).roundToInt(),
                        pixelsPerSource * localScale,
                    )
                BaseMultiResolutionImage(base, hiRes)
            } else {
                base
            }
        val hotX = (shape.hotX * pixelsPerSource).roundToInt().coerceIn(0, best.width - 1)
        val hotY = (shape.hotY * pixelsPerSource).roundToInt().coerceIn(0, best.height - 1)
        return toolkit.createCustomCursor(image, Point(hotX, hotY), "gorc-remote-${shape.id}")
    }

    /** 预乘 RGBA → TYPE_INT_ARGB_PRE（同样是预乘，直接写像素，不经颜色转换）。 */
    private fun toImage(shape: CursorShape): BufferedImage {
        val image = BufferedImage(shape.width, shape.height, BufferedImage.TYPE_INT_ARGB_PRE)
        val data = (image.raster.dataBuffer as DataBufferInt).data
        val pixels = shape.pixels
        for (i in 0 until shape.width * shape.height) {
            val r = pixels[i * 4].toInt() and 0xFF
            val g = pixels[i * 4 + 1].toInt() and 0xFF
            val b = pixels[i * 4 + 2].toInt() and 0xFF
            val a = pixels[i * 4 + 3].toInt() and 0xFF
            data[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return image
    }

    /** 在 width × height 的透明画布左上角按 [ratio] 缩放画出光标。 */
    private fun render(
        source: BufferedImage,
        width: Int,
        height: Int,
        ratio: Double,
    ): BufferedImage {
        val canvas = BufferedImage(max(1, width), max(1, height), BufferedImage.TYPE_INT_ARGB_PRE)
        val graphics = canvas.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(
                source,
                0,
                0,
                max(1, (source.width * ratio).roundToInt()),
                max(1, (source.height * ratio).roundToInt()),
                null,
            )
        } finally {
            graphics.dispose()
        }
        return canvas
    }

    private data class CacheKey(
        val shapeId: Long,
        val remoteScale: Float,
        val localScale: Double,
    )

    private companion object {
        const val MAX_CACHED = 32
    }
}
