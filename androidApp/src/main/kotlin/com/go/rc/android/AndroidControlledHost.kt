package com.go.rc.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import androidx.activity.result.ActivityResult
import androidx.core.content.ContextCompat
import com.go.rc.R
import com.go.rc.controlled.ControlledHost
import com.go.rc.core.engine.AndroidAudioHost
import com.go.rc.core.engine.AndroidScreenGeometry
import com.go.rc.core.engine.AndroidScreenHost
import com.go.rc.core.log.Logger
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.session.link.FileTransfer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Android 被控（ADR-026）：把共享屏幕的系统授权、前台服务、无障碍服务与会话浮条接到共享代码与原生引擎上。
 *
 * 一次会话的顺序：用户点“接受” → [onSessionChanged] 显示浮条 → 引擎要采集、还没有授权 → [requestCapture] 弹出系统的共享屏幕
 * 授权 → 允许后启动 [ScreenCaptureService]（系统要求先有前台服务才能拿到 MediaProjection）→ [onProjectionStarted] →
 * 引擎建好编码器后经 [attach] 接上画面。会话结束、用户在系统里停止共享时全部收回。对方只传文件时（ADR-042）不申请共享屏幕，
 * 改由 [FileSessionService] 让会话在后台存活。
 *
 * 系统创建的两个服务经 [current] 找到它；界面重建后由新的实例接替。
 */
internal class AndroidControlledHost(
    private val context: Context,
    private val launchConsent: (Intent) -> Unit,
    /** 弹出系统的“录制音频”授权，结果经 [onSoundPermissionResult] 回来。 */
    private val launchSoundPermission: () -> Unit,
) : ControlledHost,
    AndroidScreenHost,
    AndroidAudioHost {
    private val log = Logger("host")
    private val main = Handler(Looper.getMainLooper())
    private val projections = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val screen = ScreenProjection(context, main, ::onProjectionStopped)
    private val mutableDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** 以下只在主线程上访问。 */
    private var peerName: String? = null
    private var filesOnly = false
    private var consentPending = false
    private var fileText: String? = null

    /** 对方可以听声音（ADR-045）；每次会话只问一次“录制音频”。 */
    private var soundAllowed = false
    private var soundAsked = false
    private var soundText: String? = null

    // ---- ControlledHost ----------------------------------------------------------------------------

    override val inputInjector: InputInjector = AccessibilityInjector(context)

    override val inputEnabled: StateFlow<Boolean> = ControlAccessibilityService.connected

    override val disconnectRequests: Flow<Unit> = mutableDisconnects.asSharedFlow()

    override fun openInputSettings() {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun requestScreenCapture() = requestCapture()

    override fun onSessionChanged(
        peerName: String?,
        filesOnly: Boolean,
    ) {
        main.post {
            this.peerName = peerName
            this.filesOnly = filesOnly
            if (peerName != null) {
                showBanner(peerName)
                // 不共享屏幕就没有采集的前台服务，切到别的应用后会话要另靠一个存活。
                if (filesOnly) startFileService(peerName)
            } else {
                soundAsked = false
                ControlAccessibilityService.instance?.hideBanner()
                screen.stop()
                context.stopService(Intent(context, ScreenCaptureService::class.java))
                context.stopService(Intent(context, FileSessionService::class.java))
            }
        }
    }

    private fun showBanner(peerName: String) {
        val title = context.getString(if (filesOnly) R.string.session_banner_files else R.string.session_banner, peerName)
        ControlAccessibilityService.instance?.showBanner(title, ::requestDisconnect)
    }

    private fun startFileService(peerName: String) {
        try {
            ContextCompat.startForegroundService(context, FileSessionService.startIntent(context, peerName))
        } catch (e: IllegalStateException) {
            // 应用在后台时系统不让启动前台服务（Android 12 起）；会话照常，只是可能很快被系统暂停。
            log.w(e) { "应用在后台，没能启动传文件的前台服务" }
        }
    }

    override fun onFileTransfer(transfer: FileTransfer?) {
        val text =
            transfer?.let {
                val percent = if (it.totalBytes > 0) it.doneBytes * 100 / it.totalBytes else 0
                context.getString(if (it.incoming) R.string.session_files_putting else R.string.session_files_taking, it.name, percent)
            }
        main.post {
            fileText = text
            showBannerDetail()
        }
    }

    override fun onSoundAllowed(allowed: Boolean) {
        main.post { soundAllowed = allowed }
    }

    override fun onSoundSharing(sharing: Boolean) {
        main.post {
            soundText = if (sharing) context.getString(R.string.session_sound) else null
            showBannerDetail()
        }
    }

    /** 浮条的第二行：传文件时写文件，否则写正在传声音。 */
    private fun showBannerDetail() {
        ControlAccessibilityService.instance?.showBannerDetail(fileText ?: soundText)
    }

    /** 浮条、通知上的“断开”。 */
    fun requestDisconnect() {
        mutableDisconnects.tryEmit(Unit)
    }

    /** 用户在会话中途才开启无障碍服务：补上浮条。 */
    fun onInputServiceConnected() {
        peerName?.let(::showBanner)
        showBannerDetail()
    }

    // ---- 共享屏幕的授权 ----------------------------------------------------------------------------

    override val isCapturing: Boolean get() = screen.active

    override fun requestCapture() {
        main.post {
            if (peerName == null || consentPending || screen.active) return@post
            consentPending = true
            // 先问声音再问屏幕：允许共享屏幕以后用户多半就离开应用了，后台弹不出授权。
            if (soundAllowed && !soundAsked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasPermission(request = false)) {
                soundAsked = true
                launchSoundPermission()
            } else {
                launchConsent(consentIntent())
            }
        }
    }

    /** Android 14 起系统默认让用户选“单个应用”，远程控制需要整个屏幕。 */
    private fun consentIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projections.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            projections.createScreenCaptureIntent()
        }

    /** 答应不答应都接着申请共享屏幕：没有声音照样能用。 */
    fun onSoundPermissionResult() {
        if (peerName == null) consentPending = false else launchConsent(consentIntent())
    }

    fun onConsentResult(result: ActivityResult) {
        consentPending = false
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            log.i { "用户没有允许共享屏幕" }
            return
        }
        if (peerName == null) return
        ContextCompat.startForegroundService(context, ScreenCaptureService.startIntent(context, result.resultCode, data, peerName))
    }

    /** [ScreenCaptureService] 进入前台后调用；会话已经结束就立即停掉，不留下没人看的共享。 */
    fun onProjectionStarted(projection: MediaProjection) {
        if (peerName == null) {
            projection.stop()
            context.stopService(Intent(context, ScreenCaptureService::class.java))
            return
        }
        log.i { "开始共享屏幕" }
        screen.start(projection)
    }

    /** 用户在系统的状态栏提示里点了停止共享，或系统在锁屏时停止：没有画面的操控没有意义，结束会话。 */
    private fun onProjectionStopped() {
        log.i { "屏幕共享已被停止，结束会话" }
        requestDisconnect()
    }

    // ---- 引擎的采集（采集线程、会话线程上调用）------------------------------------------------------

    override fun geometry(): AndroidScreenGeometry? = screen.geometry()

    override fun attach(
        surface: Surface,
        width: Int,
        height: Int,
    ): Boolean = screen.attach(surface, width, height)

    override fun detach() = screen.detach()

    // ---- 声音（引擎的会话线程上调用）---------------------------------------------------------------

    /** 只在共享屏幕之前问（[requestCapture]）；之后用户在系统设置里打开的，引擎每隔几秒会再来看。 */
    override fun hasPermission(request: Boolean): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun createRecord(bufferBytes: Int): AudioRecord? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) screen.audioRecord(bufferBytes) else null

    companion object {
        /** 当前界面的实例；没有界面时为 null，此时服务自行退出。 */
        @Volatile
        var current: AndroidControlledHost? = null
    }
}
