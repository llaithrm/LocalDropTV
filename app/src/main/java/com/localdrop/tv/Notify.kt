package com.localdrop.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/** "Received a file / message" notifications, shown even when the app is closed. */
object Notify {
    private const val CH_IN = "incoming"
    private var nextId = 100

    private fun channel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_IN) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_IN, ctx.getString(R.string.notif_incoming_channel), NotificationManager.IMPORTANCE_HIGH))
            }
        }
    }

    fun received(ctx: Context, title: String, text: String) {
        if (!Cfg.notify) return
        try {
            channel(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val open = PendingIntent.getActivity(
                ctx, 1,
                Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_INBOX)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
            )
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CH_IN) else @Suppress("DEPRECATION") Notification.Builder(ctx)
            @Suppress("DEPRECATION")
            b.setSmallIcon(R.drawable.ic_app)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
            synchronized(this) { nextId++ }
            nm.notify(nextId, b.build())
        } catch (_: Exception) {
        }
    }
}
