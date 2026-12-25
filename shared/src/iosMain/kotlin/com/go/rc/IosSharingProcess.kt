package com.go.rc

import com.go.rc.controlled.SharingCommand
import com.go.rc.controlled.SharingProcess
import com.go.rc.controlled.SharingStatus
import com.go.rc.core.log.Logger
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LocalLink
import com.go.rc.core.signal.connectLocalLink
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.ReplayKit.RPSystemBroadcastPickerView
import platform.UIKit.UIButton
import platform.UIKit.UIControlEventTouchUpInside
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNUserNotificationCenter

/**
 * 主应用这一侧（ADR-032）：连着扩展就是正在共享，断开就是结束了。扩展没有启动时每秒看一次钥匙串，不耗电；应用在后台时
 * 整个进程被系统挂起，回到前台自然继续。
 */
internal class IosSharingProcess(
    private val shared: IosSharedData,
    override val handsOver: Boolean,
) : SharingProcess {
    private val log = Logger("share")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableStatus = MutableStateFlow<SharingStatus?>(null)
    private val connection = MutableStateFlow<LocalLink?>(null)
    private var picker: RPSystemBroadcastPickerView? = null

    private val mutableHandingOver = MutableStateFlow(false)

    override val status: StateFlow<SharingStatus?> = mutableStatus.asStateFlow()

    override val handingOver: StateFlow<Boolean> = mutableHandingOver.asStateFlow()

    init {
        scope.launch {
            while (isActive) {
                try {
                    val keys = shared.link()
                    if (keys == null) {
                        delay(RETRY_MILLIS)
                        continue
                    }
                    connectLocalLink(keys).use { opened ->
                        log.i { "已连上屏幕共享" }
                        connection.value = opened
                        opened.incoming.collect { mutableStatus.value = SharingJson.decodeFromString<SharingStatus>(it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 没有在共享，或扩展刚退出。
                }
                connection.value = null
                mutableStatus.value = null
                delay(RETRY_MILLIS)
            }
        }
    }

    override suspend fun handOver(
        publicKey: String,
        permissions: Set<SessionPermission>,
        relayed: Boolean,
    ): Int? {
        mutableHandingOver.value = true
        try {
            if (status.value == null) presentPicker()
            // 用户在系统窗口里取消时没有任何通知，只能等到超时。
            val ready =
                withTimeoutOrNull(PICKER_TIMEOUT_MILLIS) {
                    status.first { it != null }
                    send(SharingCommand.Expect(publicKey, permissions))
                    status.first { it?.expecting == publicKey && (relayed || it.lanAddress != null) }
                }
            if (ready == null) {
                log.i { "用户没有开始共享屏幕" }
                return null
            }
            return if (relayed) 0 else ready.lanAddress?.let(LanAddress::parse)?.port
        } finally {
            // 留一点时间把“换到哪里”发给对方，之后主应用才断开服务器、停止监听。
            scope.launch {
                delay(FAREWELL_MILLIS)
                mutableHandingOver.value = false
            }
        }
    }

    /**
     * 系统只允许用户从它自己的按钮开始广播。[RPSystemBroadcastPickerView] 就是那个按钮，这里替用户点一下，弹出的系统窗口
     * 仍要用户确认“开始直播”。
     */
    @OptIn(ExperimentalForeignApi::class)
    private fun presentPicker() {
        // 扩展运行期间还有人连进来时，主应用多半在后台，扩展靠通知叫用户回来确认。
        UNUserNotificationCenter
            .currentNotificationCenter()
            .requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ -> }
        scope.launch(Dispatchers.Main) {
            val view = picker ?: RPSystemBroadcastPickerView(CGRectMake(0.0, 0.0, 44.0, 44.0)).also { picker = it }
            view.preferredExtension = broadcastExtensionId()
            view.showsMicrophoneButton = false
            val button = view.subviews.filterIsInstance<UIButton>().firstOrNull()
            if (button == null) log.w { "系统的广播按钮不可用" } else button.sendActionsForControlEvents(UIControlEventTouchUpInside)
        }
    }

    override fun send(command: SharingCommand) {
        val target = connection.value ?: return
        scope.launch {
            try {
                target.send(SharingJson.encodeToString(SharingCommand.serializer(), command))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(e) { "没能通知屏幕共享" }
            }
        }
    }

    /** 从安装包里找扩展的标识：重签后主应用与扩展的 Bundle ID 都会变，不能写死。 */
    @OptIn(ExperimentalForeignApi::class)
    private fun broadcastExtensionId(): String? {
        val directory = NSBundle.mainBundle.builtInPlugInsPath ?: return null
        val names =
            NSFileManager.defaultManager
                .contentsOfDirectoryAtPath(directory, error = null)
                .orEmpty()
                .filterIsInstance<String>()
        return names.firstOrNull { it.endsWith(".appex") }?.let { NSBundle.bundleWithPath("$directory/$it")?.bundleIdentifier }
    }

    private companion object {
        const val RETRY_MILLIS = 1_000L

        /** 含用户看清系统窗口、点开始与 3 秒倒计时；加上确认窗口的 30 秒，要短于主控端等待的 80 秒。 */
        const val PICKER_TIMEOUT_MILLIS = 40_000L
        const val FAREWELL_MILLIS = 1_000L
    }
}
