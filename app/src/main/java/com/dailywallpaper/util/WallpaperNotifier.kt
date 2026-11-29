package com.dailywallpaper.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.dailywallpaper.MainActivity
import com.dailywallpaper.R
import java.io.File

/** 每日壁纸更新通知 */
object WallpaperNotifier {

    const val CHANNEL_ID = "wallpaper_updates"
    const val NOTIFICATION_ID = 1001

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "壁纸更新",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "每日壁纸自动更换完成后的通知"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun notifyWallpaperUpdated(context: Context, title: String, copyright: String, imageFile: File?) {
        if (!notificationsAllowed(context)) return

        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("每日壁纸已更新")
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                if (copyright.isBlank()) title else "$title\n$copyright"
            ))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        // 附上壁纸缩略图（存在本地文件时）
        if (imageFile != null && imageFile.exists()) {
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                val bmp = BitmapFactory.decodeFile(imageFile.absolutePath, opts)
                if (bmp != null) builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(bmp))
            } catch (_: Exception) {
                // 缩略图失败不影响通知
            }
        }

        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // 忽略：无通知权限
        }
    }

    /**
     * 图已下载，但系统没真正接受写入（部分 ROM / 第三方桌面会静默忽略）。
     * 用同一条通知 ID 覆盖"已更新"，并直接跳到系统壁纸界面，避免继续误导用户。
     */
    fun notifyApplyNotVerified(context: Context, title: String, note: String) {
        if (!notificationsAllowed(context)) return

        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_COMPAT, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("壁纸已下载，但系统没接受")
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$title\n\n$note\n\n点此用系统方式设置（兼容各品牌桌面）"
            ))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // 忽略：无通知权限
        }
    }

    private fun notificationsAllowed(context: Context): Boolean {
        return !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
}
