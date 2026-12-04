package com.localdrop.tv

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display

/**
 * Dual-display QR Presenter (Part 4):
 *  - Shows a compact dismissible QR popup dialog inside MainActivity when foreground.
 *  - Launches compact dialog-themed QrActivity (`http://IP:Port` + selectable IP:Port text)
 *    when explicitly requested from the notification or TV Studio command router.
 *  - Never attaches global TYPE_APPLICATION_OVERLAY windows on DeX (prevents S8+ DeX locks).
 *  - Updates live if Wi-Fi IP or Server Port changes.
 */
object QrOverlayManager {
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null

    @Volatile var dexOverlayShowing = false
        private set

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun currentUrl(): String = "http://${Util.ip()}:${Cfg.activePort}"

    fun showEverywhere(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        val ext = Util.externalDisplay(c)
        val act = MainActivity.activeInstance()

        // Prefer a normal native AlertDialog popup inside MainActivity whenever foreground (never locks screen!)
        if (act != null && !act.isFinishing) {
            act.runOnUiThread { act.showQrPopupDialog() }
            return
        }
        val st = DisplayController.state
        launchQrActivityOnDisplay(c, if (ext != null && st.displayId == ext.id) ext.id else Display.DEFAULT_DISPLAY)
    }

    fun launchQrActivityOnDisplay(ctx: Context, displayId: Int) {
        BlackBox.record("I", "QR", "Launching QrActivity", "display" to displayId)
        val i = Intent(ctx, QrActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(QrActivity.EXTRA_DISPLAY, displayId)
        try {
            if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= 26) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
                ctx.startActivity(i, opts)
            } else {
                ctx.startActivity(i)
            }
        } catch (_: Exception) {
            try {
                ctx.startActivity(i)
            } catch (_: Exception) {
            }
        }
    }

    fun showDexOverlay(ctx: Context, displayId: Int) {
        launchQrActivityOnDisplay(ctx, displayId)
    }

    fun hideDexOverlay() {
        dexOverlayShowing = false
    }

    fun refreshIfShowing() {
        main.post {
            QrActivity.refreshActive()
        }
    }
}
