package com.go.rc.android

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.go.rc.R
import com.go.rc.core.log.Logger

/**
 * 对方只传文件时的前台服务（ADR-042）：没有共享屏幕，切到别的应用后会话靠它存活；常驻通知显示谁在传，并可断开。
 * 由 [AndroidControlledHost] 启动与停止。
 */
class FileSessionService : Service() {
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
        val peer = intent?.getStringExtra(EXTRA_PEER).orEmpty()
        val notification =
            sessionNotification(getString(R.string.session_banner_files, peer), getString(R.string.session_notification_files))
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, SESSION_NOTIFICATION_ID, notification, type)
        if (host == null) stopSelf()
        return START_NOT_STICKY
    }

    /** Android 15 起一天里最多运行 6 小时，到时不停下应用会被系统结束。会话还在，只是切到后台后不再保证不断。 */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        Logger("host").w { "只传文件的前台服务到了系统的时限" }
        stopSelf()
    }

    companion object {
        private const val EXTRA_PEER = "peer"

        fun startIntent(
            context: Context,
            peerName: String,
        ): Intent = Intent(context, FileSessionService::class.java).putExtra(EXTRA_PEER, peerName)
    }
}
