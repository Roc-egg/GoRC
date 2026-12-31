package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.realtime.KeyModifiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** 复制粘贴文件进行到哪一步（ADR-044）。 */
enum class ClipboardStage {
    /** 正在放进对方的剪贴板。 */
    SENDING,

    /** 放好了，也替用户按了粘贴。 */
    PASTED,

    /** 放好了，等的时候用户做过别的，要自己再按一次。 */
    PLACED,

    /** 对方复制了文件，等用户决定拿不拿。 */
    OFFERED,

    /** 正在拿到本机。 */
    FETCHING,

    /** 已在本机的剪贴板里。 */
    FETCHED,

    /** 没有成功，原因见 [ClipboardCard.reason]。 */
    FAILED,
}

/** 画面上那张小卡片的内容（docs/01 §8.2）。 */
data class ClipboardCard(
    val stage: ClipboardStage,
    /** 第一项的名字。 */
    val name: String,
    val items: Int,
    /** 对方来不及算、本机还在准备时为 null。 */
    val totalBytes: Long? = null,
    val doneBytes: Long = 0,
    val reason: FileProblem? = null,
    /** 从对方到本机。 */
    val incoming: Boolean = false,
)

/** [FileTransfers] 收齐以后怎么放进剪贴板，以及剪贴板里有什么可以给对方取。 */
internal interface ClipboardLink {
    /** 写成了才返回 true。 */
    suspend fun place(paths: List<String>): Boolean

    /** 第 [copy] 次复制的文件；不是最近公布的那一次时为 null。 */
    fun copied(copy: Long): List<String>?
}

/** 两端都用：收齐的放进本机剪贴板；被控端另外记着公布给主控端的那一次复制。 */
@OptIn(ExperimentalAtomicApi::class)
internal class LocalCopies(
    private val sync: ClipboardSync,
    private val store: ClipboardStore,
) : ClipboardLink {
    private class Copy(
        val number: Long,
        val paths: List<String>,
    )

    private val latest = AtomicReference<Copy?>(null)
    private val count = AtomicLong(0)

    override suspend fun place(paths: List<String>): Boolean = sync.place(ClipboardContent.Files(paths))

    override fun copied(copy: Long): List<String>? = latest.load()?.takeIf { it.number == copy }?.paths

    /** 本机复制了 [files]（为 null 表示不同步的别的内容）：要告诉主控端的话。算大小时又复制了别的就不用说了，返回 null。 */
    suspend fun describe(files: ClipboardContent.Files?): ControlMessage.ClipboardFiles? {
        val number = count.addAndFetch(1)
        latest.store(files?.let { Copy(number, it.paths) })
        if (files == null) return ControlMessage.ClipboardFiles(number, items = 0)
        val bytes = store.measure(files.paths)
        if (count.load() != number) return null
        return ControlMessage.ClipboardFiles(number, files.paths.size, baseName(files.paths.first()), bytes)
    }

    /** 本机复制了经 `gorc-aux` 同步的文字、图片：之前公布的不再给。 */
    fun forget() {
        count.addAndFetch(1)
        latest.store(null)
    }
}

/** 主控端发键鼠之前先问它（ADR-044）。在界面线程上调用，不能等。 */
internal interface PasteGuard {
    /** 返回 true 表示这次按键不发给对方。 */
    fun onKey(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Boolean

    /** 用户按了鼠标，或输入了文字。 */
    fun onOtherAction()
}

/** 对方系统的粘贴快捷键：macOS 为 Cmd+V，其余为 Ctrl+V。 */
internal class PasteShortcut(
    meta: Boolean,
) {
    /** 修饰键的 HID 用法码与它在 [KeyModifiers] 里的位。 */
    val modifier = if (meta) FIRST_MODIFIER + 3 else FIRST_MODIFIER
    val mask = if (meta) KeyModifiers.LEFT_META else KeyModifiers.LEFT_CTRL

    /** 左右都算。 */
    private val either = mask or (mask shl 4)

    /** 按着的修饰键只有它，没有别的；大小写锁定不算。 */
    fun isHeldAlone(modifiers: Int): Boolean = (modifiers and SIDES).let { it != 0 && it and either.inv() == 0 }

    fun matches(
        usage: Int,
        modifiers: Int,
    ) = usage == KEY_V && isHeldAlone(modifiers)

    companion object {
        const val KEY_V = 0x19
        private const val FIRST_MODIFIER = 0xE0
        private const val SIDES = 0xFF

        fun isModifier(usage: Int) = usage in FIRST_MODIFIER..FIRST_MODIFIER + 7

        /** 按着的键里的修饰键，换成 [KeyModifiers] 的位图：两者顺序相同。 */
        fun modifiersOf(held: Set<Int>): Int = held.filter(::isModifier).fold(0) { mask, usage -> mask or (1 shl (usage - FIRST_MODIFIER)) }
    }
}

/** 路径的最后一段，只供显示。 */
internal fun baseName(path: String): String =
    path
        .trimEnd('/', '\\')
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .ifEmpty { path }

/**
 * 主控端：在电脑之间复制粘贴文件（docs/03 §9.5、ADR-044）。
 *
 * 本机复制的文件不马上传：用户在画面里按下对方系统的粘贴快捷键时，[InputSender] 先来问 [guard]，这里拦下那次按键、开始传，
 * 对方放进剪贴板后再替用户按一次。等的时候用户在画面里点过、打过字，就不自动按，免得贴错地方。
 * 对方复制的文件只显示一张卡片，用户点了才取。两边比谁后复制：对方后来又复制了东西，粘贴照常发过去。
 *
 * 状态只在 [run] 的协程里改；按键在界面线程上来，只看一个原子量，不等协程。
 */
@OptIn(ExperimentalAtomicApi::class)
class ClipboardFiles internal constructor(
    private val files: FileTransfers,
    /** 在对方那里替用户按一次粘贴（[InputSender.paste]）；没有按成返回 false。 */
    private val paste: (PasteShortcut) -> Boolean,
    remotePlatform: DevicePlatform,
) {
    private val log = Logger("clipboard")
    private val actions = Channel<Action>(Channel.UNLIMITED)
    private val mutableCard = MutableStateFlow<ClipboardCard?>(null)

    /** 现在要显示的卡片；没有时为 null。 */
    val card: StateFlow<ClipboardCard?> = mutableCard.asStateFlow()

    private enum class Gate {
        /** 照常发给对方。 */
        FORWARD,

        /** 本机剪贴板里是更新的文件：拦下，先传过去。 */
        UPLOAD,

        /** 正在传：多按几次也不发，传完会替用户按。 */
        WAIT,
    }

    private val gate = AtomicReference(Gate.FORWARD)
    private val shortcut = PasteShortcut(meta = remotePlatform == DevicePlatform.MACOS)

    /** 拦下了按下，也要拦下抬起。 */
    private val swallowing = AtomicBoolean(false)

    /** 开始传以后，用户在画面里做过别的。 */
    private val touched = AtomicBoolean(false)

    // 以下只在 run 的协程里访问。
    private var ready = false
    private var local: List<String>? = null
    private var offer: ControlMessage.ClipboardFiles? = null
    private var lastTag = 0L

    /** 正在传的那一次；为 null 时传输列表里的都是以前的。 */
    private var running: Long? = null
    private var hiding: Job? = null
    private var timers: CoroutineScope? = null

    /** 用户点了“拿到本机”。 */
    fun fetch() {
        actions.trySend(Action.Fetch)
    }

    /** 用户点了“取消”。 */
    fun cancel() {
        actions.trySend(Action.Cancel)
    }

    /** 对方在 `caps` 里说支持；换了连接会再说一次。 */
    internal fun onPeerReady() {
        actions.trySend(Action.Ready)
    }

    /** 本机剪贴板的内容，会话开始时的也算；为 null 表示认不得。 */
    internal fun onLocalCopy(content: ClipboardContent?) {
        actions.trySend(Action.LocalCopy((content as? ClipboardContent.Files)?.paths))
    }

    /** 对方的剪贴板变了；[files] 为 null 表示变成了别的（文字、图片）。 */
    internal fun onRemoteCopy(files: ControlMessage.ClipboardFiles?) {
        actions.trySend(Action.RemoteCopy(files?.takeIf { it.items > 0 }))
    }

    /** [InputSender] 发每个按键之前先问它。 */
    internal val guard =
        object : PasteGuard {
            override fun onKey(
                usage: Int,
                pressed: Boolean,
                modifiers: Int,
            ): Boolean {
                if (!pressed) return usage == PasteShortcut.KEY_V && swallowing.exchange(false)
                if (shortcut.matches(usage, modifiers) && gate.load() != Gate.FORWARD) {
                    swallowing.store(true)
                    actions.trySend(Action.Paste)
                    return true
                }
                if (!PasteShortcut.isModifier(usage)) touched.store(true)
                return false
            }

            override fun onOtherAction() = touched.store(true)
        }

    internal suspend fun run() =
        coroutineScope {
            timers = this
            launch {
                files.transfers.collect { rows -> rows.lastOrNull { it.clipboard != null }?.let { actions.send(Action.Progress(it)) } }
            }
            for (action in actions) {
                when (action) {
                    Action.Ready -> {
                        ready = true
                    }

                    is Action.LocalCopy -> {
                        // 正在传的已经不是最新的了，放过去会冲掉刚复制的文字。
                        if (mutableCard.value?.stage == ClipboardStage.SENDING) abandon()
                        local = action.paths
                    }

                    is Action.RemoteCopy -> {
                        if (mutableCard.value?.stage == ClipboardStage.SENDING) abandon()
                        local = null
                        offer = action.files
                        val busy = running != null
                        if (!busy) {
                            show(
                                action.files?.let { ClipboardCard(ClipboardStage.OFFERED, it.name, it.items, it.bytes, incoming = true) },
                                OFFER_MILLIS,
                            )
                        }
                    }

                    Action.Paste -> {
                        upload()
                    }

                    Action.Fetch -> {
                        val wanted = offer
                        if (wanted != null && running == null) {
                            begin(ClipboardCard(ClipboardStage.FETCHING, wanted.name, wanted.items, wanted.bytes, incoming = true))
                            files.fetchCopied(wanted.copy, wanted.name, wanted.items, lastTag)
                        }
                    }

                    Action.Cancel -> {
                        // 取消了还拦着，用户就再也贴不了对方自己的东西；要传就重新复制一次。
                        if (mutableCard.value?.stage == ClipboardStage.SENDING) local = null
                        abandon()
                    }

                    is Action.Progress -> {
                        onProgress(action.row)
                    }

                    is Action.Hide -> {
                        if (mutableCard.value === action.card) mutableCard.value = null
                    }
                }
                val sending = mutableCard.value?.stage == ClipboardStage.SENDING
                gate.store(
                    if (sending) {
                        Gate.WAIT
                    } else if (ready && local != null) {
                        Gate.UPLOAD
                    } else {
                        Gate.FORWARD
                    },
                )
            }
        }

    private fun upload() {
        touched.store(false)
        val paths = local ?: return
        // 正在传时又按了一次：还是想贴在这里。
        if (mutableCard.value?.stage == ClipboardStage.SENDING) return
        // 正从对方拿的不管了：用户改主意要往那边贴。
        if (running != null) abandon()
        log.i { "把 ${paths.size} 项文件放进对方的剪贴板" }
        begin(ClipboardCard(ClipboardStage.SENDING, baseName(paths.first()), paths.size))
        files.sendToClipboard(paths, lastTag)
    }

    private fun begin(card: ClipboardCard) {
        lastTag += 1
        running = lastTag
        show(card, null)
    }

    /** 停掉正在传的，收起卡片。 */
    private fun abandon() {
        val tag = running ?: return
        running = null
        files.transfers.value
            .filter { it.clipboard == tag && !it.finished }
            .forEach { files.cancel(it.id) }
        show(null, null)
    }

    private fun onProgress(row: FileTransfer) {
        val card = mutableCard.value
        if (row.clipboard != running || card == null) {
            // 刚开始就取消的，那时列表里还没有它。
            if (row.finished) {
                files.remove(row.id)
            } else if (row.clipboard != running) {
                files.cancel(row.id)
            }
            return
        }
        val current = card.copy(totalBytes = row.totalBytes.takeIf { row.fileCount > 0 } ?: card.totalBytes, doneBytes = row.doneBytes)
        if (!row.finished) {
            mutableCard.value = current
            return
        }
        running = null
        files.remove(row.id)
        when {
            row.state != FileTransferState.DONE -> {
                show(current.copy(stage = ClipboardStage.FAILED, reason = row.reason), RESULT_MILLIS)
            }

            card.stage == ClipboardStage.FETCHING -> {
                show(current.copy(stage = ClipboardStage.FETCHED), RESULT_MILLIS)
            }

            else -> {
                // 对方的剪贴板里已经是这些文件，再按粘贴就照常发过去。
                local = null
                val pasted = !touched.load() && paste(shortcut)
                if (pasted) {
                    show(current.copy(stage = ClipboardStage.PASTED), PASTED_MILLIS)
                } else {
                    show(current.copy(stage = ClipboardStage.PLACED), RESULT_MILLIS)
                }
            }
        }
    }

    private fun show(
        card: ClipboardCard?,
        millis: Long?,
    ) {
        hiding?.cancel()
        mutableCard.value = card
        if (card == null || millis == null) return
        hiding =
            timers?.launch {
                delay(millis)
                actions.send(Action.Hide(card))
            }
    }

    private sealed interface Action {
        data object Ready : Action

        class LocalCopy(
            val paths: List<String>?,
        ) : Action

        class RemoteCopy(
            val files: ControlMessage.ClipboardFiles?,
        ) : Action

        data object Paste : Action

        data object Fetch : Action

        data object Cancel : Action

        class Progress(
            val row: FileTransfer,
        ) : Action

        class Hide(
            val card: ClipboardCard,
        ) : Action
    }

    private companion object {
        /** 对方复制了文件：等用户决定的时间。 */
        const val OFFER_MILLIS = 15_000L
        const val PASTED_MILLIS = 2_500L
        const val RESULT_MILLIS = 10_000L
    }
}
