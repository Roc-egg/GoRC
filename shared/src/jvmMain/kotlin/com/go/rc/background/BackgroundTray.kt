package com.go.rc.background

import com.go.rc.core.log.Log
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.background_explained
import gorc.shared.generated.resources.background_open
import gorc.shared.generated.resources.background_quit
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.awt.AWTException
import java.awt.Image
import java.awt.MouseInfo
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.JDialog
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * 托盘图标：点一下打开窗口，右键的菜单里有“退出”。
 *
 * 菜单用 Swing 的而不用 AWT 自带的 [java.awt.PopupMenu]：后者在 Windows 上按 JVM 的默认编码选字体，中文会变成方块。
 */
internal class BackgroundTray private constructor(
    private val icon: TrayIcon,
) {
    fun explain() =
        SwingUtilities.invokeLater {
            icon.displayMessage(APP_NAME, text(Res.string.background_explained), TrayIcon.MessageType.NONE)
        }

    companion object {
        const val APP_NAME = "Go远程"

        /** 没有托盘（多数 Wayland 桌面）时返回 null。 */
        fun install(
            image: BufferedImage,
            open: () -> Unit,
            quit: () -> Unit,
        ): BackgroundTray? {
            if (!SystemTray.isSupported()) return null
            return try {
                val tray = SystemTray.getSystemTray()
                val size = tray.trayIconSize
                val icon = TrayIcon(image.forTray(size.width, size.height), APP_NAME).apply { isImageAutoSize = true }
                icon.addMouseListener(TrayMouse(open) { showMenu(open, quit) })
                tray.add(icon)
                BackgroundTray(icon)
            } catch (e: AWTException) {
                Log.w("background", e) { "放不了托盘图标" }
                null
            }
        }

        private fun BufferedImage.forTray(
            width: Int,
            height: Int,
        ): Image {
            // 高分屏上系统会放大，多给一倍像素。
            val target = BufferedImage(width * 2, height * 2, BufferedImage.TYPE_INT_ARGB)
            var source = this
            // 一次缩小太多会有锯齿，逐次减半。
            while (source.width >= target.width * 2) source = source.scaledTo(source.width / 2, source.height / 2)
            val graphics = target.createGraphics()
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            graphics.drawImage(source, 0, 0, target.width, target.height, null)
            graphics.dispose()
            return target
        }

        private fun BufferedImage.scaledTo(
            width: Int,
            height: Int,
        ): BufferedImage {
            val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val graphics = scaled.createGraphics()
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(this, 0, 0, width, height, null)
            graphics.dispose()
            return scaled
        }
    }
}

/** 左键打开，右键出菜单。不同系统在按下或抬起时报告“该出菜单了”，两处都看，只出一次。 */
private class TrayMouse(
    private val open: () -> Unit,
    private val menu: () -> Unit,
) : MouseAdapter() {
    override fun mouseClicked(event: MouseEvent) {
        if (event.button == MouseEvent.BUTTON1 && !event.isPopupTrigger) open()
    }

    override fun mousePressed(event: MouseEvent) {
        if (event.isPopupTrigger) menu()
    }

    override fun mouseReleased(event: MouseEvent) {
        if (event.isPopupTrigger) menu()
    }
}

/** 在鼠标旁边弹出菜单。菜单要挂在一个能得到焦点的窗口上，点别处时才会收起；用完就丢掉。 */
internal fun showMenu(
    open: () -> Unit,
    quit: () -> Unit,
): JPopupMenu? {
    val at = MouseInfo.getPointerInfo()?.location ?: return null
    try {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    } catch (e: Exception) {
        Log.i("background") { "用不了系统样式的菜单：${e::class.simpleName}" }
    }
    val anchor =
        JDialog().apply {
            isUndecorated = true
            type = Window.Type.UTILITY
            isAlwaysOnTop = true
            setSize(1, 1)
            location = at
        }
    val menu =
        JPopupMenu().apply {
            add(JMenuItem(text(Res.string.background_open)).apply { addActionListener { open() } })
            addSeparator()
            add(JMenuItem(text(Res.string.background_quit)).apply { addActionListener { quit() } })
        }
    menu.addPopupMenuListener(
        object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(event: PopupMenuEvent) = Unit

            // 点中的那一项在这之后才执行，等它做完再丢掉窗口。
            override fun popupMenuWillBecomeInvisible(event: PopupMenuEvent) = SwingUtilities.invokeLater { anchor.dispose() }

            override fun popupMenuCanceled(event: PopupMenuEvent) = Unit
        },
    )
    anchor.addWindowFocusListener(
        object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) {
                menu.isVisible = false
            }
        },
    )
    anchor.isVisible = true
    anchor.toFront()
    menu.show(anchor.contentPane, 0, 0)
    return menu
}

private fun text(resource: org.jetbrains.compose.resources.StringResource): String = runBlocking { getString(resource) }
