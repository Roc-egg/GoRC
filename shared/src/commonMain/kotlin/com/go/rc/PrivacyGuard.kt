package com.go.rc

import androidx.compose.ui.graphics.ImageBitmap
import com.go.rc.controlled.PrivacyHost
import com.go.rc.core.log.Log
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.PrivacyCover
import com.go.rc.core.rtc.PrivacyScreen
import com.go.rc.core.rtc.SessionLock
import com.go.rc.core.session.link.PrivacyControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 隐私屏与断开后锁屏（docs/01 §8.4、ADR-034）：会话期间按本机的设置盖住屏幕，结束时撤掉。
 *
 * 开关与内容由本机的设置决定，会话中改了立即生效。主控端经 [request] 只能在本机打开了隐私屏时临时撤掉、再盖上。
 * 不管谁打开的，“正在被控制 · 断开”的浮条始终在它之上：用黑屏盖住受害人的电脑是诈骗常用的手法。
 */
internal class PrivacyGuard(
    /** 隐私屏；与 [host] 有一个为 null 时本机不能提供（Linux，ADR-036），只剩断开后锁屏。 */
    private val screen: PrivacyScreen?,
    private val host: PrivacyHost?,
    private val lock: SessionLock?,
    private val displays: () -> List<DisplayDescriptor>,
    /** 设置里没有改过文字时用的那一句，跟随界面语言。 */
    private val defaultText: suspend () -> String,
    private val scope: CoroutineScope,
    private val lockSettleMillis: Long = LOCK_SETTLE_MILLIS,
) : PrivacyControl {
    private val coverable = screen != null && host != null
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(ControlMessage.PrivacyState(available = false, active = false))
    override val state: StateFlow<ControlMessage.PrivacyState> = mutableState.asStateFlow()

    private val settings = MutableStateFlow(AppSettings())

    // 以下由 mutex 保护。
    private var session: AppSettings? = null

    /** 现在应该盖着；[covered] 为实际盖住的显示器，屏幕关着、没盖成时与它不一致。 */
    private var wanted = false
    private var covered: List<DisplayDescriptor> = emptyList()

    /** 画上去的图片；用户换了一张时要重画。 */
    private var drawnImage: ImageBitmap? = null
    private var failures = 0
    private var watch: Job? = null

    /** 正在进行的会话停顿一会儿就按新的来：隐私屏上的文字是逐字输入的，不必每个字都重画。 */
    fun applySettings(next: AppSettings) {
        val previous = settings.value
        settings.value = next
        if (previous.privacyScreen != next.privacyScreen || previous.lockAfterControl != next.lockAfterControl) {
            Log.i(LOG_TAG) { "隐私屏${if (next.privacyScreen) "开" else "关"}，断开后锁屏${if (next.lockAfterControl) "开" else "关"}" }
        }
        scope.launch {
            delay(SETTINGS_SETTLE_MILLIS)
            // 等的时候又改了，由后面那一次来做。
            if (settings.value == next) update(next)
        }
    }

    private suspend fun update(next: AppSettings) =
        mutex.withLock {
            val previous = session ?: return@withLock
            session = next
            if (!coverable) return@withLock
            val turnedOn = next.privacyScreen && !previous.privacyScreen
            val redraw = previous.privacyBackground != next.privacyBackground || previous.privacyText != next.privacyText
            when {
                !next.privacyScreen -> uncover()

                // 主控端临时撤掉的，换背景、改文字时不盖回去。
                turnedOn || (redraw && wanted) -> cover(next)
            }
            publish()
        }

    /** 会话开始：先盖好再返回，调用方随后才让对方看到画面、开始操作。盖不上时会话照常，主控端看得到“没有盖上”。 */
    suspend fun onSessionStarted() =
        mutex.withLock {
            val current = settings.value
            session = current
            if (current.privacyScreen && coverable) cover(current)
            publish()
        }

    /** 会话结束：要锁屏时先锁好再撤，桌面不会露出来。 */
    suspend fun onSessionEnded() =
        mutex.withLock {
            if (session == null) return@withLock
            session = null
            if (settings.value.lockAfterControl && lock != null && io { lock.lock() }) delay(lockSettleMillis)
            uncover()
            publish()
        }

    override fun request(on: Boolean) {
        scope.launch {
            mutex.withLock {
                val current = session?.takeIf { it.privacyScreen && coverable } ?: return@withLock
                if (on == wanted) return@withLock
                Log.i(LOG_TAG) { if (on) "主控端重新盖上隐私屏" else "主控端临时撤掉隐私屏" }
                if (on) cover(current) else uncover()
                publish()
            }
        }
    }

    private suspend fun cover(current: AppSettings) {
        wanted = true
        failures = 0
        draw(current)
        // 一直盯着：会话开始时屏幕可能关着，对方一动鼠标就亮了；中途也会插上显示器、改分辨率。
        if (watch == null) {
            watch =
                scope.launch {
                    while (isActive) {
                        delay(DISPLAY_CHECK_MILLIS)
                        mutex.withLock {
                            val active = session
                            val changed = active?.privacyBackground == PrivacyBackground.IMAGE && host?.image?.value !== drawnImage
                            if (active != null && wanted && (changed || io { displays() }.layout() != covered.layout())) {
                                draw(active)
                                publish()
                            }
                        }
                    }
                }
        }
    }

    private suspend fun draw(current: AppSettings) {
        if (screen == null || host == null) return
        val targets = io { displays() }
        if (targets.isEmpty()) {
            covered = emptyList()
            return
        }
        if (failures >= MAX_FAILURES) return
        val text = current.privacyText ?: defaultText()
        drawnImage = host.image.value
        val covers =
            targets.map {
                PrivacyCover(
                    it.id,
                    it.width,
                    it.height,
                    host.render(it.width, it.height, current.privacyBackground, text),
                )
            }
        if (io { screen.show(covers) }) {
            covered = targets
            failures = 0
        } else {
            covered = emptyList()
            failures += 1
        }
    }

    private suspend fun uncover() {
        watch?.cancel()
        watch = null
        if (!wanted) return
        wanted = false
        covered = emptyList()
        io { screen?.hide() }
    }

    private fun publish() {
        mutableState.value =
            ControlMessage.PrivacyState(available = coverable && session?.privacyScreen == true, active = covered.isNotEmpty())
    }

    /** 名称、刷新率变了不用重画。 */
    private fun List<DisplayDescriptor>.layout() =
        map { listOf(it.id, it.x.toLong(), it.y.toLong(), it.width.toLong(), it.height.toLong()) }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.Default) { block() }

    private companion object {
        const val LOG_TAG = "privacy"

        /** 屏幕亮起、插上显示器后最多露出这么久。 */
        const val DISPLAY_CHECK_MILLIS = 500L

        const val SETTINGS_SETTLE_MILLIS = 300L

        /** 连续这么多次盖不上就不再试，免得每半秒重画一遍；主控端重新打开时从头算。 */
        const val MAX_FAILURES = 5

        /** 系统的锁屏界面出现需要一点时间，等它盖住桌面再撤。 */
        const val LOCK_SETTLE_MILLIS = 1_500L
    }
}
