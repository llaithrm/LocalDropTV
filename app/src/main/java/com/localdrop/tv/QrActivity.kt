package com.localdrop.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import java.lang.ref.WeakReference

/**
 * Compact native Dialog-themed QR popup showing `http://[PHONE_IP]:[PORT]`.
 * Sized strictly around content (`Theme.Material.Dialog.NoActionBar`), so it never covers
 * the full screen and closes immediately on outside touch, ✕, Close, or Back key.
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
        setFinishOnTouchOutside(true)
        if (Cfg.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = Ui.dp(this@QrActivity, 16)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(15, 23, 42))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleTv = TextView(this).apply {
            text = Cfg.name
            setTextColor(Color.WHITE)
            textSize = Ui.scaledSp(this@QrActivity, 17f)
            setTypeface(null, Typeface.BOLD)
        }
        val topClose = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = Ui.scaledSp(this@QrActivity, 14f)
            background = GradientDrawable().apply {
                setColor(Color.rgb(51, 65, 85))
                cornerRadius = Ui.dp(this@QrActivity, 8).toFloat()
            }
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(topClose, LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 34)))

        val qrWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = Ui.dp(this@QrActivity, 12).toFloat()
            }
            val p = Ui.dp(this@QrActivity, 8)
            setPadding(p, p, p, p)
        }
        qrImg = ImageView(this)
        val qrPx = Ui.dp(this, if (Ui.isDexDisplay(this)) 240 else 190)
        qrWrap.addView(qrImg, LinearLayout.LayoutParams(qrPx, qrPx))

        urlTv = TextView(this).apply {
            setTextColor(Color.rgb(56, 189, 248))
            textSize = Ui.scaledSp(this@QrActivity, 15.5f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        infoTv = TextView(this).apply {
            setTextColor(Color.rgb(203, 213, 225))
            textSize = Ui.scaledSp(this@QrActivity, 12f)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        val closeBtn = Button(this).apply {
            text = "إغلاق"
            isAllCaps = false
            textSize = Ui.scaledSp(this@QrActivity, 14f)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(51, 65, 85))
                cornerRadius = Ui.dp(this@QrActivity, 10).toFloat()
            }
            setPadding(Ui.dp(this@QrActivity, 22), Ui.dp(this@QrActivity, 8), Ui.dp(this@QrActivity, 22), Ui.dp(this@QrActivity, 8))
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }

        card.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(qrWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 10)
            bottomMargin = Ui.dp(this@QrActivity, 10)
        })
        card.addView(urlTv)
        card.addView(infoTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 6)
            bottomMargin = Ui.dp(this@QrActivity, 12)
        })
        card.addView(closeBtn)

        val sc = ScrollView(this).apply { addView(card) }
        setContentView(sc)
        try {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setLayout(Ui.dp(this, 360), ViewGroup.LayoutParams.WRAP_CONTENT)
        } catch (_: Exception) {
        }
        refreshQr()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        Cfg.firstLaunchDone = true
        finish()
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
        urlTv.text = "$url\nIP: $ip · Port: $port"
        val srv = if (ServerService.http?.running == true) "السيرفر يعمل" else "جارٍ التشغيل..."
        infoTv.text = "$srv · ${st.mode.uppercase()} (D${st.displayId}: ${st.width}×${st.height})"

        if (url != lastUrl) {
            lastUrl = url
            try {
                qrImg.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, 400, 400))
            } catch (_: Exception) {
            }
        }
    }
}
