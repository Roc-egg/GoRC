package com.go.rc.controlled

import androidx.compose.ui.graphics.ImageBitmap
import com.go.rc.PrivacyBackground
import kotlinx.coroutines.flow.StateFlow

/**
 * 隐私屏里需要宿主提供的部分（桌面，ADR-034）：用户选的图片，以及把内容画成一张图。盖住屏幕由原生引擎完成
 * （[com.go.rc.core.rtc.PrivacyScreen]）。
 */
interface PrivacyHost {
    /** 用户选的背景图；还没有选过时为 null。 */
    val image: StateFlow<ImageBitmap?>

    /** 弹出系统的文件选择窗口，把选中的图片存一份到应用目录：原文件之后移动、删除都不影响。 */
    suspend fun chooseImage(): ImageChoice

    /** 按 [width] × [height] 画出隐私屏，返回不透明的 BGRA 像素。 */
    suspend fun render(
        width: Int,
        height: Int,
        background: PrivacyBackground,
        text: String,
    ): ByteArray
}

enum class ImageChoice {
    CHOSEN,
    CANCELLED,

    /** 不是图片，或格式不支持。 */
    UNREADABLE,
}
