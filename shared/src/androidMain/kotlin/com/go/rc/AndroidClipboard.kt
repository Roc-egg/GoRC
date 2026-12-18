package com.go.rc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.go.rc.core.session.link.ClipboardAccess

/**
 * Android 的系统剪贴板（docs/03 §9.4）。会话层每 500 ms 调一次 [readText]，而 Android 12 起应用每读一次别的应用复制的内容
 * 系统就会提示“已粘贴”——所以不在轮询时读，改为监听剪贴板变化（应用在前台时才会收到），变了才读一次缓存起来。
 * 会话开始前就在剪贴板里的内容从不读取，天然满足“不同步会话前复制的内容”。
 */
class AndroidClipboard(
    context: Context,
) : ClipboardAccess {
    private val manager = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    @Volatile
    private var latest: String? = null

    init {
        manager.addPrimaryClipChangedListener {
            latest =
                runCatching {
                    manager.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.text
                        ?.toString()
                }.getOrNull()
        }
    }

    override fun readText(): String? = latest

    override fun writeText(text: String) {
        runCatching {
            latest = text
            manager.setPrimaryClip(ClipData.newPlainText("GoRC", text))
        }
    }
}
