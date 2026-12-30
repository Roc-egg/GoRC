package com.go.rc.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.go.rc.R

/** 会话期间的常驻通知：谁连着、能做什么，点“断开”结束。两种前台服务（共享屏幕、只传文件）共用。 */
internal fun Service.sessionNotification(
    title: String,
    text: String,
): Notification {
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, getString(R.string.session_channel), NotificationManager.IMPORTANCE_LOW),
    )
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val disconnect =
        PendingIntent.getService(
            this,
            1,
            Intent(this, javaClass).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
    return NotificationCompat
        .Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setContentIntent(open)
        .setOngoing(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(0, getString(R.string.session_disconnect), disconnect)
        .build()
}

/** 通知上的“断开”。 */
internal const val ACTION_DISCONNECT = "com.go.rc.action.DISCONNECT"

internal const val SESSION_NOTIFICATION_ID = 1

private const val CHANNEL_ID = "session"
