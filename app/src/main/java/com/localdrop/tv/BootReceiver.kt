package com.localdrop.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** "Start with the phone": server at once, then the screen-capture consent screen. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        Cfg.init(ctx)
        if (!Cfg.autostart) return
        ServerService.start(ctx, Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_START))
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_AUTO, true))
        } catch (_: Exception) {
        }
    }
}
