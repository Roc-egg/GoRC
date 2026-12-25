package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.SystemFlavorMap

/**
 * 桌面（Windows / macOS / Linux）系统剪贴板的文本读写，供会话同步剪贴板（docs/03 §9.4）。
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

    /** 引擎给临时内容加的标记（paste_text.cpp）；要先登记，AWT 才会把这个系统类型报上来。 */
    private val typedFlavor by lazy {
        DataFlavor("$TYPED_TYPE;class=java.io.InputStream").also {
            (SystemFlavorMap.getDefaultFlavorMap() as? SystemFlavorMap)?.addFlavorForUnencodedNative(TYPED_TYPE, it)
        }
    }

    override fun readText(): String? {
        val system = clipboard ?: return null
        return try {
            // Linux 上引擎借剪贴板输入文字（ADR-036）：那是对方刚打的字，不是本机复制的内容，不能再发回去。
            // 读完再看一次：可能恰好在读之前换上。
            if (system.isDataFlavorAvailable(typedFlavor) || !system.isDataFlavorAvailable(DataFlavor.stringFlavor)) return null
            (system.getData(DataFlavor.stringFlavor) as? String).takeUnless { system.isDataFlavorAvailable(typedFlavor) }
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

    private companion object {
        const val TYPED_TYPE = "application/x-gorc-typed"
    }
}
