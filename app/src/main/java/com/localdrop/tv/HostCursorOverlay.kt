package com.localdrop.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Draws a crisp software pointer arrow onto ANY active display (Display 0 or DeX Display 1)
 * using createDisplayContext(display) + TYPE_APPLICATION_OVERLAY when SYSTEM_ALERT_WINDOW is granted,
 * falling back to InputService's Accessibility overlay on Display 0 when overlay permission is off.
 */
object HostCursorOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var wm: WindowManager? = null
    private var view: ArrowView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var attachedDisplayId = -1
    private val autoHide = Runnable { hide() }

    private class ArrowView(ctx: Context) : View(ctx) {
        var activePress = false
            set(v) {
                if (field != v) {
                    field = v
                    invalidate()
                }
            }
        private val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
        private val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.6f; color = Color.rgb(15, 23, 42) }
        private val pRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.rgb(56, 189, 248) }
        private val path = Path().apply {
            moveTo(2f, 2f)
            lineTo(2f, 26f)
            lineTo(8f, 20f)
            lineTo(13f, 30f)
            lineTo(17f, 28f)
            lineTo(12f, 18f)
            lineTo(20f, 18f)
            close()
        }

        override fun onDraw(c: Canvas) {
            if (activePress) c.drawCircle(5f, 5f, 10f, pRing)
            c.drawPath(path, pFill)
            c.drawPath(path, pStroke)
        }
    }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun canOverlay(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
    }

    fun show(displayId: Int, pxX: Float, pxY: Float, pressed: Boolean) {
        val c = appCtx ?: return
        if (!canOverlay(c)) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                val st = DisplayController.state
                InputService.inst?.showCursor(
                    (pxX / st.width.coerceAtLeast(1)).coerceIn(0f, 1f),
                    (pxY / st.height.coerceAtLeast(1)).coerceIn(0f, 1f),
                    pressed,
                )
            }
            return
        }
        main.post {
            // Never attach TYPE_APPLICATION_OVERLAY via createDisplayContext onto DeX/secondary displays:
            // Android's InputDispatcher draws native hardware cursor for SOURCE_MOUSE on DeX, whereas
            // raw createDisplayContext overlays on Android 8/9 DeX can stretch full-screen and lock mouse input.
            if (displayId != Display.DEFAULT_DISPLAY) {
                removeInternal()
                return@post
            }
            try {
                if (attachedDisplayId != Display.DEFAULT_DISPLAY || view == null || wm == null) {
                    removeInternal()
                    val wmgr = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val v = ArrowView(c)
                    val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
                    val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    val params = WindowManager.LayoutParams(48, 48, type, flags, PixelFormat.TRANSLUCENT).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = pxX.toInt()
                        y = pxY.toInt()
                    }
                    wmgr.addView(v, params)
                    wm = wmgr
                    view = v
                    lp = params
                    attachedDisplayId = Display.DEFAULT_DISPLAY
                }
                val v = view ?: return@post
                val p = lp ?: return@post
                v.activePress = pressed
                p.x = pxX.toInt()
                p.y = pxY.toInt()
                wm?.updateViewLayout(v, p)
                main.removeCallbacks(autoHide)
                main.postDelayed(autoHide, 8000)
            } catch (_: Exception) {
                removeInternal()
            }
        }
    }

    fun hide() {
        main.post {
            main.removeCallbacks(autoHide)
            removeInternal()
            InputService.inst?.hideCursor()
        }
    }

    private fun removeInternal() {
        val v = view
        val w = wm
        view = null
        wm = null
        lp = null
        attachedDisplayId = -1
        if (v != null && w != null) {
            try { w.removeViewImmediate(v) } catch (_: Exception) {}
        }
    }
}
