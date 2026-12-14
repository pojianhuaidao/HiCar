package com.pojianhuaidao.hc.update

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.pojianhuaidao.hc.AppIntents
import com.pojianhuaidao.hc.R

/**
 * 自动检查发现新版本时提醒一声：一条静音的低优先级通知，点了打开应用（用来点「关于」里的下载安装）。
 * 车主关掉通知权限就不发，不额外打扰。
 */
internal object UpdateNotify {

    private const val TAG = "UpdateNotify"
    private const val CHANNEL_ID = "update"
    private const val NOTIFICATION_ID = 2

    fun notifyFound(context: Context, release: UpdateChecker.Release) {
        val manager = NotificationManagerCompat.from(context)
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.about_notify_channel))
            .setShowBadge(false)
            .build()
        manager.createNotificationChannel(channel)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.about_notify_title, release.versionName))
            .setContentText(context.getString(R.string.about_notify_text))
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(AppIntents.openApp(context))
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "更新通知失败：${e.message}")
        }
    }
}
