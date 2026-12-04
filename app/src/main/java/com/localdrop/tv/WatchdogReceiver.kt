package com.localdrop.tv

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * External Watchdog receiver triggered by AlarmManager when ServerService is killed/removed,
 * restarted, or scheduled periodically. Ensures Studio Server restarts automatically if
 * Cfg.serverEnabled && Cfg.watchdogEnabled are ON.
 */
class WatchdogReceiver : BroadcastReceiver() {
    companion object {
        const val ACT_WATCHDOG = "com.localdrop.tv.WATCHDOG"
        private const val REQ_CODE = 8701

        private fun pending(ctx: Context): PendingIntent {
            val i = Intent(ctx, WatchdogReceiver::class.java).setAction(ACT_WATCHDOG)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags)
        }

        fun scheduleNext(ctx: Context, delayMs: Long = 5000L) {
            Cfg.init(ctx)
            if (!Cfg.serverEnabled || !Cfg.watchdogEnabled) return
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = pending(ctx)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1000L)
            try {
                when {
                    Build.VERSION.SDK_INT >= 23 -> am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    Build.VERSION.SDK_INT >= 19 -> am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    else -> am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: SecurityException) {
                try {
                    if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }

        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            try {
                am.cancel(pending(ctx))
            } catch (_: Exception) {
            }
        }
    }

    override fun onReceive(ctx: Context, intent: Intent?) {
        Cfg.init(ctx)
        BlackBox.init(ctx)
        if (!Cfg.serverEnabled || !Cfg.watchdogEnabled) return
        val httpRunning = ServerService.http?.running == true
        if (!ServerService.serviceAlive || !httpRunning) {
            BlackBox.bump("watchdog.revive")
            BlackBox.record("W", "WATCHDOG", "Alarm Watchdog restarting ServerService", "serviceAlive" to ServerService.serviceAlive, "httpRunning" to httpRunning)
            try {
                ServerService.start(ctx, Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_START))
            } catch (e: Exception) {
                Cfg.lastError = "Watchdog restart failed: ${e.message}"
                BlackBox.record("E", "WATCHDOG", "Alarm restart failed", "err" to e.message)
            }
        }
        scheduleNext(ctx, 15_000L)
    }
}
