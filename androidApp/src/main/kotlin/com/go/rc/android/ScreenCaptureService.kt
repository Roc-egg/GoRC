package com.go.rc.android

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.go.rc.R
import com.go.rc.core.log.Logger

/**
 * 共享屏幕期间的前台服务：系统要求 MediaProjection 在 mediaProjection 类型的前台服务里使用，切到别的应用后会话也靠它存活。
 * 常驻通知显示谁在控制，并可断开。只在被控会话中运行，由 [AndroidControlledHost] 启动与停止。
 */
class ScreenCaptureService : Service() {
    private val log = Logger("host")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val host = AndroidControlledHost.current
        if (intent?.action == ACTION_DISCONNECT) {
            host?.requestDisconnect()
            return START_NOT_STICKY
        }
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        val peer = intent?.getStringExtra(EXTRA_PEER).orEmpty()
        val notification = sessionNotification(getString(R.string.session_banner, peer), getString(R.string.session_notification_text))
        ServiceCompat.startForeground(this, SESSION_NOTIFICATION_ID, notification, type)
        if (host == null || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            val projection = manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), data)
            if (projection != null) host.onProjectionStarted(projection) else stopSelf()
        } catch (e: SecurityException) {
            log.w(e) { "系统没有给出屏幕共享授权" }
            stopSelf()
        }
        // 授权只对这一次有效，进程被杀后重启服务没有意义。
        return START_NOT_STICKY
    }

    companion object {
        private const val EXTRA_RESULT = "result"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_PEER = "peer"

        /** [data] 是系统授权弹窗返回的结果，只能用一次。 */
        fun startIntent(
            context: Context,
            resultCode: Int,
            data: Intent,
            peerName: String?,
        ): Intent =
            Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT, resultCode)
                .putExtra(EXTRA_DATA, data)
                .putExtra(EXTRA_PEER, peerName)
    }
}
