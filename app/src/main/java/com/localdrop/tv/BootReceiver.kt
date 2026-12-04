package com.localdrop.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Boot & package-update receiver: automatically starts Studio Server + Watchdog on boot
 * when Cfg.autostart && Cfg.serverEnabled are enabled.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        Cfg.init(ctx)
        BlackBox.init(ctx)
        BlackBox.record("STATE", "BOOT", "BootReceiver triggered", "action" to intent?.action, "autostart" to Cfg.autostart, "enabled" to Cfg.serverEnabled)
        if (!Cfg.autostart || !Cfg.serverEnabled) return
        try {
            ServerService.start(ctx, Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_START))
            if (Cfg.watchdogEnabled) WatchdogReceiver.scheduleNext(ctx, 5000L)
        } catch (e: Exception) {
            Cfg.lastError = "Boot start failed: ${e.message}"
        }
    }
}
