package com.go.rc.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.go.rc.core.log.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android 应用内更新（ADR-037）：把 APK 交给系统的安装器，用户在系统窗口里确认。系统只允许同一把签名覆盖安装，
 * 被换过的安装包装不上。调试版的签名与发布版不同，返回 null，只提示去下载。
 */
fun androidUpdateInstaller(context: Context): UpdateInstaller? {
    val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    return if (debuggable) null else AndroidUpdateInstaller(context.applicationContext)
}

private class AndroidUpdateInstaller(
    private val context: Context,
) : UpdateInstaller {
    override val packageSuffix: String = "-android.apk"
    override val downloadDirectory: String = File(context.cacheDir, "updates").path

    override suspend fun install(
        file: String,
        version: AppVersion,
    ): UpdateFailure {
        if (!context.packageManager.canRequestPackageInstalls()) {
            // “允许来自此来源的应用”只能由用户在系统设置里打开。
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            context.startActivity(settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return UpdateFailure.PERMISSION
        }
        val result = CompletableDeferred<UpdateFailure>()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    receiverContext: Context,
                    intent: Intent,
                ) {
                    when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                            confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }

                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            result.complete(UpdateFailure.CANCELLED)
                        }

                        else -> {
                            Log.w("update") { "系统没有安装：状态 $status" }
                            result.complete(UpdateFailure.INSTALL)
                        }
                    }
                }
            }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            withContext(Dispatchers.IO) { commit(File(file)) }
            // 装成功时系统会结束本进程，不会走到这里之后。
            result.await()
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private fun commit(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            // 系统要往里面填安装状态，必须可变；写明本应用，别的应用收不到也改不了。
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val callback = Intent(ACTION_RESULT).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(context, id, callback, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
            session.commit(pending.intentSender)
        }
    }

    private companion object {
        const val ACTION_RESULT = "com.go.rc.UPDATE_RESULT"
    }
}
