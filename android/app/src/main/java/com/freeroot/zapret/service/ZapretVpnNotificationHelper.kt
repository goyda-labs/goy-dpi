package com.freeroot.zapret.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.freeroot.zapret.MainActivity
import com.freeroot.zapret.R

/**
 * Вспомогательный класс для создания и обновления уведомления в шторке (Foreground Notification).
 */
object ZapretVpnNotificationHelper {

    const val CHANNEL_ID = "zapret_vpn_channel"
    const val NOTIFICATION_ID = 1001

    /**
     * Создает канал уведомлений на Android 8.0+ (API 26+).
     */
    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Служба Zapret VPN"
            val descriptionText = "Уведомление о состоянии туннеля VPN, DPI и Telegram Proxy"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager: NotificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Строит объект Notification с кнопкой "Отключить" и отображением текущего статуса соединения.
     */
    fun buildNotification(context: Context, statusText: String, profileName: String = ""): Notification {
        createNotificationChannel(context)

        // Интент для клика по уведомлению (открытие главного экрана)
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val mainPendingIntent = PendingIntent.getActivity(
            context,
            0,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Интент для кнопки "Отключить"
        val stopIntent = Intent(context, ZapretVpnService::class.java).apply {
            action = ZapretVpnService.ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            context,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (profileName.isNotBlank()) "Zapret VPN: $profileName" else "Zapret VPN"

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(statusText)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(mainPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Отключить",
                stopPendingIntent
            )
            .build()
    }
}
