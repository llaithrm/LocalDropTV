package com.localdrop.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import java.lang.ref.WeakReference

/**
 * Full-screen QR display (Phone or DeX) showing `http://[PHONE_IP]:[PORT]`
 * and manual IP:Port entry underneath. Auto-updates whenever IP, Port, or Mode changes.
 */
class QrActivity : Activity() {
    companion object {
        const val EXTRA_DISPLAY = "display_id"
        private var activeRef: WeakReference<QrActivity>? = null

        fun refreshActive() {
            activeRef?.get()?.refreshQr()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var qrImg: ImageView
    private lateinit var titleTv: TextView
    private lateinit var urlTv: TextView
    private lateinit var infoTv: TextView
    private var lastUrl = ""
    private var lastSig = ""

    private val ticker = object : Runnable {
        override fun run() {
            refreshQr()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        DisplayController.init(this)
        activeRef = WeakReference(this)
        if (Cfg.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(9, 14, 24))
            val p = Ui.dp(this@QrActivity, 24)
            setPadding(p, p, p, p)
        }

        titleTv = TextView(this).apply {
            text = Cfg.name
            setTextColor(Color.WHITE)
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val subTv = TextView(this).apply {
            text = "Scan from another phone to open the Studio Remote Controller"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 14f
            gravity = Gravity.CENTER
        }

        val qrWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = Ui.dp(this@QrActivity, 18).toFloat()
            }
            val p = Ui.dp(this@QrActivity, 14)
            setPadding(p, p, p, p)
        }
        qrImg = ImageView(this)
        val qrPx = Ui.dp(this, 260)
        qrWrap.addView(qrImg, LinearLayout.LayoutParams(qrPx, qrPx))

        urlTv = TextView(this).apply {
            setTextColor(Color.rgb(56, 189, 248))
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        infoTv = TextView(this).apply {
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val dexBtn = Button(this).apply {
            text = "Show on DeX Screen"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(14, 165, 233))
                cornerRadius = Ui.dp(this@QrActivity, 12).toFloat()
            }
            setPadding(Ui.dp(this@QrActivity, 16), Ui.dp(this@QrActivity, 10), Ui.dp(this@QrActivity, 16), Ui.dp(this@QrActivity, 10))
            setOnClickListener {
                val ext = Util.externalDisplay(this@QrActivity)
                if (ext != null) QrOverlayManager.showDexOverlay(this@QrActivity, ext.id)
                else Ui.toast(this@QrActivity, "No external DeX/HDMI display connected")
            }
        }
        val closeBtn = Button(this).apply {
            text = "Continue to App"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 41, 59))
                cornerRadius = Ui.dp(this@QrActivity, 12).toFloat()
            }
            setPadding(Ui.dp(this@QrActivity, 16), Ui.dp(this@QrActivity, 10), Ui.dp(this@QrActivity, 16), Ui.dp(this@QrActivity, 10))
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }
        btnRow.addView(dexBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = Ui.dp(this@QrActivity, 10)
        })
        btnRow.addView(closeBtn)

        root.addView(titleTv)
        root.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 6)
            bottomMargin = Ui.dp(this@QrActivity, 18)
        })
        root.addView(qrWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = Ui.dp(this@QrActivity, 18)
        })
        root.addView(urlTv)
        root.addView(infoTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 8)
            bottomMargin = Ui.dp(this@QrActivity, 22)
        })
        root.addView(btnRow)

        setContentView(root)
        refreshQr()
    }

    override fun onResume() {
        super.onResume()
        activeRef = WeakReference(this)
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1000)
        refreshQr()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        if (activeRef?.get() === this) activeRef = null
        super.onDestroy()
    }

    private fun refreshQr() {
        val ip = Util.ip()
        val port = Cfg.activePort
        val url = "http://$ip:$port"
        val st = DisplayController.state
        val sig = "$url|${st.mode}|${st.displayId}|${st.width}x${st.height}|${ServerService.http?.running}"
        if (sig == lastSig) return
        lastSig = sig

        titleTv.text = Cfg.name
        urlTv.text = "$url\nIP: $ip   ·   Port: $port"
        val srv = if (ServerService.http?.running == true) "Server Running" else "Starting Server..."
        infoTv.text = "$srv  ·  Mode: ${st.mode.uppercase()} (Display ${st.displayId}, ${st.width}×${st.height})\nhttp://${Cfg.mdnsHost()}:$port"

        if (url != lastUrl) {
            lastUrl = url
            try {
                qrImg.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, 520, 520))
            } catch (_: Exception) {
            }
        }
    }
}
