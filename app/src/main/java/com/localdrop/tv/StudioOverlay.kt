package com.localdrop.tv

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * TV Studio Lower-Third Overlay & Active-Display KeepScreenOn manager (Part 5 + Part 2).
 * Renders cleanly on Display 0 OR DeX Display 1 using createDisplayContext(activeDisplay).
 */
object StudioOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null

    private var ltWm: WindowManager? = null
    private var ltView: LinearLayout? = null
    private var ltTitle: TextView? = null
    private var ltSub: TextView? = null
    private var ltDisplayId = -1

    @Volatile var lowerThirdVisible = false
        private set
    @Volatile var currentTitle = ""
        private set
    @Volatile var currentSubtitle = ""
        private set

    private var wakeWm: WindowManager? = null
    private var wakeView: View? = null
    private var wakeDisplayId = -1

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun canOverlay(ctx: Context): Boolean = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)

    fun showLowerThird(title: String, subtitle: String) {
        val c = appCtx ?: return
        currentTitle = title.trim()
        currentSubtitle = subtitle.trim()
        if (currentTitle.isEmpty() && currentSubtitle.isEmpty()) {
            hideLowerThird()
            return
        }
        lowerThirdVisible = true
        val did = DisplayController.state.displayId
        if (!canOverlay(c)) {
            // If StudioStageActivity is open, update its in-app lower third; otherwise note permission gap
            if (!StudioStageActivity.updateLowerThird(currentTitle, currentSubtitle, true)) {
                Cfg.lastError = "Lower Third overlay requires Draw Over Other Apps permission (or Studio stage open)"
            }
            return
        }
        main.post {
            try {
                if (ltView == null || ltDisplayId != did) {
                    removeLowerThirdInternal()
                    val dm = c.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                    val d = dm.getDisplay(did) ?: dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@post
                    val dctx = c.createDisplayContext(d)
                    val wm = dctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

                    val box = LinearLayout(dctx).apply {
                        orientation = LinearLayout.VERTICAL
                        val px = Ui.dp(dctx, 22)
                        val py = Ui.dp(dctx, 12)
                        setPadding(px, py, px, py)
                        background = GradientDrawable(
                            GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(Color.argb(235, 14, 165, 233), Color.argb(235, 15, 23, 42))
                        ).apply {
                            cornerRadius = Ui.dp(dctx, 14).toFloat()
                            setStroke(Ui.dp(dctx, 2), Color.argb(180, 255, 255, 255))
                        }
                    }
                    val t = TextView(dctx).apply {
                        setTextColor(Color.WHITE)
                        textSize = 20f
                        setTypeface(null, Typeface.BOLD)
                    }
                    val s = TextView(dctx).apply {
                        setTextColor(Color.rgb(226, 232, 240))
                        textSize = 14f
                    }
                    box.addView(t)
                    box.addView(s)

                    val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
                    val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        flags,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.BOTTOM or Gravity.START
                        x = Ui.dp(dctx, 28)
                        y = Ui.dp(dctx, 42)
                    }
                    wm.addView(box, lp)
                    ltWm = wm
                    ltView = box
                    ltTitle = t
                    ltSub = s
                    ltDisplayId = d.displayId
                }
                ltTitle?.text = currentTitle
                ltTitle?.visibility = if (currentTitle.isEmpty()) View.GONE else View.VISIBLE
                ltSub?.text = currentSubtitle
                ltSub?.visibility = if (currentSubtitle.isEmpty()) View.GONE else View.VISIBLE
            } catch (e: Exception) {
                Cfg.lastError = "Lower Third error: ${e.message}"
                removeLowerThirdInternal()
            }
        }
    }

    fun hideLowerThird() {
        lowerThirdVisible = false
        StudioStageActivity.updateLowerThird("", "", false)
        main.post { removeLowerThirdInternal() }
    }

    private fun removeLowerThirdInternal() {
        val v = ltView
        val w = ltWm
        ltView = null
        ltWm = null
        ltTitle = null
        ltSub = null
        ltDisplayId = -1
        if (v != null && w != null) {
            try { w.removeViewImmediate(v) } catch (_: Exception) {}
        }
    }

    fun onDisplayChanged() {
        if (lowerThirdVisible) showLowerThird(currentTitle, currentSubtitle)
        syncKeepScreenOn()
    }

    fun syncKeepScreenOn() {
        val c = appCtx ?: return
        if (!Cfg.keepScreenOn || !Cfg.serverEnabled) {
            main.post { removeWakeInternal() }
            return
        }
        if (!canOverlay(c)) return
        val did = DisplayController.state.displayId
        main.post {
            try {
                if (wakeView != null && wakeDisplayId == did) return@post
                removeWakeInternal()
                val dm = c.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val d = dm.getDisplay(did) ?: dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@post
                val dctx = c.createDisplayContext(d)
                val wm = dctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val v = View(dctx)
                val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                wm.addView(v, lp)
                wakeWm = wm
                wakeView = v
                wakeDisplayId = d.displayId
            } catch (_: Exception) {
                removeWakeInternal()
            }
        }
    }

    private fun removeWakeInternal() {
        val v = wakeView
        val w = wakeWm
        wakeView = null
        wakeWm = null
        wakeDisplayId = -1
        if (v != null && w != null) {
            try { w.removeViewImmediate(v) } catch (_: Exception) {}
        }
    }
}
