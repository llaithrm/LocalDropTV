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
 * force-restarted by SelfHeal, or scheduled periodically. Ensures Studio Server restarts automatically
 * if Cfg.serverEnabled && Cfg.watchdogEnabled are ON.
 */
class WatchdogReceiver : BroadcastReceiver() {
    companion object {
        const val ACT_WATCHDOG = "com.localdrop.tv.WATCHDOG"
        const val ACT_FORCE_REVIVE = "com.localdrop.tv.FORCE_REVIVE"
        const val EXTRA_REOPEN_UI = "reopen_ui"

        private const val REQ_CODE = 8701
        private const val REQ_REVIVE_1 = 8702
        private const val REQ_REVIVE_2 = 8703

        private fun pending(ctx: Context, action: String = ACT_WATCHDOG, reqCode: Int = REQ_CODE, reopenUi: Boolean = false): PendingIntent {
            val i = Intent(ctx, WatchdogReceiver::class.java).setAction(action).putExtra(EXTRA_REOPEN_UI, reopenUi)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getBroadcast(ctx, reqCode, i, flags)
        }

        private fun scheduleAlarm(ctx: Context, delayMs: Long, pi: PendingIntent) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(300L)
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

        fun scheduleNext(ctx: Context, delayMs: Long = 5000L) {
            Cfg.init(ctx)
            if (!Cfg.serverEnabled || !Cfg.watchdogEnabled) return
            scheduleAlarm(ctx, delayMs.coerceAtLeast(1000L), pending(ctx))
        }

        fun scheduleForceRevive(ctx: Context, delayMs: Long = 1200L, reopenUi: Boolean = false) {
            val code = if (delayMs < 2500L) REQ_REVIVE_1 else REQ_REVIVE_2
            scheduleAlarm(ctx, delayMs, pending(ctx, ACT_FORCE_REVIVE, code, reopenUi))
        }

        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            for (c in listOf(REQ_CODE to ACT_WATCHDOG, REQ_REVIVE_1 to ACT_FORCE_REVIVE, REQ_REVIVE_2 to ACT_FORCE_REVIVE)) {
                try {
                    am.cancel(pending(ctx, c.second, c.first))
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onReceive(ctx: Context, intent: Intent?) {
        Cfg.init(ctx)
        BlackBox.init(ctx)
        val act = intent?.action ?: ACT_WATCHDOG
        val force = act == ACT_FORCE_REVIVE
        if (!force && (!Cfg.serverEnabled || !Cfg.watchdogEnabled)) return
        if (force && !Cfg.serverEnabled) Cfg.serverEnabled = true

        val httpRunning = ServerService.http?.running == true
        if (force || !ServerService.serviceAlive || !httpRunning) {
            BlackBox.bump("watchdog.revive")
            BlackBox.record(
                "W",
                "WATCHDOG",
                if (force) "SelfHeal FORCE_REVIVE starting ServerService" else "Alarm Watchdog restarting ServerService",
                "serviceAlive" to ServerService.serviceAlive,
                "httpRunning" to httpRunning,
                "lastHeal" to Cfg.lastHealReason,
            )
            try {
                ServerService.start(ctx, Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_START))
            } catch (e: Exception) {
                Cfg.lastError = "Watchdog restart failed: ${e.message}"
                BlackBox.record("E", "WATCHDOG", "Alarm restart failed", "err" to e.message)
            }
        }
        val shouldReopen = intent?.getBooleanExtra(EXTRA_REOPEN_UI, false) == true || Cfg.reopenMainOnHeal
        if (force && shouldReopen) {
            Cfg.reopenMainOnHeal = false
            try {
                val mi = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                ctx.startActivity(mi)
            } catch (_: Exception) {
            }
        }
        if (Cfg.watchdogEnabled) scheduleNext(ctx, 15_000L)
    }
}
