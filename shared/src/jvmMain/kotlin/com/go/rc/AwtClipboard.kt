package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

/**
 * 桌面（Windows / macOS）系统剪贴板的文本读写，供会话同步剪贴板（docs/03 §9.4）。
 *
 * AWT 的剪贴板可以在后台线程访问；Windows 上别的程序正占用剪贴板时读写会抛 IllegalStateException，
 * 这里按“暂时读不到”处理（返回 null 或放弃这次写入），会话层下一轮轮询再试。内容不写日志（docs/05 §6）。
 */
class AwtClipboard : ClipboardAccess {
    // 无头环境（测试、服务器）取系统剪贴板会抛 HeadlessException：此时不同步。
    private val clipboard: Clipboard? by lazy {
        try {
            Toolkit.getDefaultToolkit().systemClipboard
        } catch (_: Exception) {
            null
        }
    }

    override fun readText(): String? {
        val system = clipboard ?: return null
        return try {
            if (system.isDataFlavorAvailable(DataFlavor.stringFlavor)) system.getData(DataFlavor.stringFlavor) as? String else null
        } catch (_: Exception) {
            // IllegalStateException（被占用）、UnsupportedFlavorException（读的瞬间内容变了）、IOException
            null
        }
    }

    override fun writeText(text: String) {
        try {
            clipboard?.setContents(StringSelection(text), null)
        } catch (_: Exception) {
            // 被别的程序占用：放弃这一次，对方下次复制时再同步
        }
    }
}
