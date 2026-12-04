package com.localdrop.tv

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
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
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder

/**
 * Dual-display QR Presenter (Part 4):
 *  - Shows full-screen QR (`http://IP:Port` + selectable IP:Port text) on Phone (Display 0) via QrActivity.
 *  - When DeX (Display 1+) is active, ALSO displays a clean window/overlay directly on the DeX TV screen
 *    (via ActivityOptions.setLaunchDisplayId or createDisplayContext overlay) so TV viewers can scan it!
 *  - Updates live if Wi-Fi IP or Server Port changes.
 */
object QrOverlayManager {
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var dexWm: WindowManager? = null
    private var dexView: View? = null
    private var dexQrImg: ImageView? = null
    private var dexAddrTv: TextView? = null
    private var dexModeTv: TextView? = null
    private var dexDisplayId = -1
    private var activeUrl = ""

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
        val actDid = act?.let { Util.currentDisplayId(it) } ?: -1

        // If MainActivity is open on foreground, show a clean native AlertDialog popup on its window
        if (act != null && !act.isFinishing) {
            act.runOnUiThread { act.showQrPopupDialog() }
        } else {
            val st = DisplayController.state
            launchQrActivityOnDisplay(c, if (ext != null && st.displayId == ext.id) ext.id else Display.DEFAULT_DISPLAY)
        }

        // If DeX secondary display is active (and not already hosting MainActivity's popup), show floating DeX QR card
        if (ext != null && !ext.isDefault && actDid != ext.id) {
            if (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c)) {
                showDexOverlay(c, ext.id)
            }
        }
    }

    fun launchQrActivityOnDisplay(ctx: Context, displayId: Int) {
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
        main.post {
            try {
                val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val d = dm.getDisplay(displayId) ?: return@post
                if (dexOverlayShowing && dexDisplayId == displayId) {
                    refreshIfShowing()
                    return@post
                }
                hideDexOverlayInternal()
                val dctx = ctx.createDisplayContext(d)
                val wm = dctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

                val root = LinearLayout(dctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    val pad = Ui.dp(dctx, 20)
                    setPadding(pad, pad, pad, pad)
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(15, 23, 42))
                        cornerRadius = Ui.dp(dctx, 18).toFloat()
                        setStroke(Ui.dp(dctx, 2), Color.rgb(56, 189, 248))
                    }
                }
                val header = LinearLayout(dctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val title = TextView(dctx).apply {
                    text = "${Cfg.name} — QR"
                    setTextColor(Color.WHITE)
                    textSize = 17f
                    setTypeface(null, Typeface.BOLD)
                }
                val closeTop = Button(dctx).apply {
                    text = "✕"
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(51, 65, 85))
                        cornerRadius = Ui.dp(dctx, 8).toFloat()
                    }
                    setOnClickListener { hideDexOverlay() }
                }
                header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                header.addView(closeTop, LinearLayout.LayoutParams(Ui.dp(dctx, 36), Ui.dp(dctx, 34)))
                val img = ImageView(dctx).apply {
                    setBackgroundColor(Color.WHITE)
                    val p = Ui.dp(dctx, 8)
                    setPadding(p, p, p, p)
                }
                val addr = TextView(dctx).apply {
                    setTextColor(Color.rgb(56, 189, 248))
                    textSize = 15f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                }
                val mode = TextView(dctx).apply {
                    setTextColor(Color.rgb(148, 163, 184))
                    textSize = 12f
                    gravity = Gravity.CENTER
                }
                val close = Button(dctx).apply {
                    text = "إغلاق"
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(51, 65, 85))
                        cornerRadius = Ui.dp(dctx, 10).toFloat()
                    }
                    setOnClickListener { hideDexOverlay() }
                }
                root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                root.addView(img, LinearLayout.LayoutParams(Ui.dp(dctx, 210), Ui.dp(dctx, 210)).apply {
                    topMargin = Ui.dp(dctx, 10)
                    bottomMargin = Ui.dp(dctx, 10)
                })
                root.addView(addr)
                root.addView(mode, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dp(dctx, 4)
                    bottomMargin = Ui.dp(dctx, 10)
                })
                root.addView(close)

                val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    flags,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.CENTER
                }

                dexWm = wm
                dexView = root
                dexQrImg = img
                dexAddrTv = addr
                dexModeTv = mode
                dexDisplayId = displayId
                dexOverlayShowing = true
                activeUrl = ""
                updateDexContent()
                wm.addView(root, lp)
            } catch (_: Exception) {
                hideDexOverlayInternal()
            }
        }
    }

    fun hideDexOverlay() {
        main.post { hideDexOverlayInternal() }
    }

    private fun hideDexOverlayInternal() {
        dexOverlayShowing = false
        val v = dexView
        val w = dexWm
        dexView = null
        dexWm = null
        dexQrImg = null
        dexAddrTv = null
        dexModeTv = null
        dexDisplayId = -1
        if (v != null && w != null) {
            try { w.removeViewImmediate(v) } catch (_: Exception) {}
        }
    }

    fun refreshIfShowing() {
        main.post {
            if (dexOverlayShowing) updateDexContent()
            QrActivity.refreshActive()
        }
    }

    private fun updateDexContent() {
        val url = currentUrl()
        val ip = Util.ip()
        val port = Cfg.activePort
        val st = DisplayController.state
        dexAddrTv?.text = "$url\nIP: $ip   Port: $port"
        dexModeTv?.text = "DeX Display #$dexDisplayId (${st.width}×${st.height})"
        if (url != activeUrl) {
            activeUrl = url
            try {
                dexQrImg?.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, 420, 420))
            } catch (_: Exception) {
            }
        }
    }
}
