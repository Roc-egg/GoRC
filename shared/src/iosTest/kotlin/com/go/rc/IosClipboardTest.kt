package com.go.rc

import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.UIKit.UIColor
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.UIKit.UIRectFill
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** iOS 剪贴板的图片（ADR-043）。用单独的剪贴板，不碰系统的那一个。 */
@OptIn(ExperimentalForeignApi::class)
class IosClipboardTest {
    private val pasteboard = UIPasteboard.pasteboardWithUniqueName()
    private val clipboard = IosClipboard(pasteboard)

    private fun picture(): UIImage {
        UIGraphicsBeginImageContextWithOptions(CGSizeMake(30.0, 20.0), true, 1.0)
        UIColor.orangeColor.setFill()
        UIRectFill(CGRectMake(0.0, 0.0, 30.0, 20.0))
        val image = UIGraphicsGetImageFromCurrentImageContext()
        UIGraphicsEndImageContext()
        return assertNotNull(image)
    }

    private fun png(): ByteArray {
        val data = assertNotNull(UIImagePNGRepresentation(picture()))
        return assertNotNull(data.bytes).reinterpret<ByteVar>().readBytes(data.length.toInt())
    }

    private fun tiff(): NSData {
        val data = NSMutableData()
        val target =
            CGImageDestinationCreateWithData(
                CFBridgingRetain(data)?.reinterpret(),
                CFBridgingRetain("public.tiff")?.reinterpret(),
                1u,
                null,
            )
        CGImageDestinationAddImage(target, picture().CGImage, null)
        assertTrue(CGImageDestinationFinalize(target))
        return data
    }

    @Test
    fun receivedPngIsAnImageForOtherApps() {
        val before = clipboard.changeCount()
        val png = png()
        clipboard.write(assertNotNull(ClipboardContent.ofImage(png)))
        assertNotEquals(before, clipboard.changeCount())
        val seen = assertNotNull(pasteboard.image, "别的应用粘贴得出图片")
        assertEquals(1, pasteboard.numberOfItems.toInt())
        assertEquals(30.0, seen.size.useContents { width })
        assertContentEquals(png, assertIs<ClipboardContent.Image>(clipboard.read()).bytes)
    }

    @Test
    fun copiedPicturesAndTextAreRead() {
        assertNull(clipboard.read())
        pasteboard.image = picture()
        val image = assertIs<ClipboardContent.Image>(clipboard.read())
        assertEquals(30 to 20, image.header.width to image.header.height)
        clipboard.writeText("文字")
        assertEquals(ClipboardContent.Text("文字"), clipboard.read())
        assertEquals("文字", clipboard.readText())
    }

    @Test
    fun formatsOthersCannotOpenBecomeJpeg() {
        // 相册里复制的是 HEIC；这里用同样不在 PNG、JPEG 之列的 TIFF 代替。
        pasteboard.setData(tiff(), "public.tiff")
        val image = assertIs<ClipboardContent.Image>(clipboard.read())
        assertEquals(ImageFormat.JPEG, image.header.format)
    }
}
