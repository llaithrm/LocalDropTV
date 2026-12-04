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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import java.lang.ref.WeakReference

/**
 * Clean dismissible popup dialog showing `http://[PHONE_IP]:[PORT]` QR and selectable address.
 * Tapping outside the card, pressing ✕ / Close, or pressing Back closes immediately (never locks screen).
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

        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(175, 4, 9, 18))
            val pad = Ui.dp(this@QrActivity, 20)
            setPadding(pad, pad, pad, pad)
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = Ui.dp(this@QrActivity, 18)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.rgb(15, 23, 42))
                cornerRadius = Ui.dp(this@QrActivity, 18).toFloat()
                setStroke(Ui.dp(this@QrActivity, 2), Color.rgb(56, 189, 248))
            }
            // Swallow clicks inside the popup card so only outside taps close
            setOnClickListener { }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleTv = TextView(this).apply {
            text = Cfg.name
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
        }
        val topClose = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 15f
            background = GradientDrawable().apply {
                setColor(Color.rgb(51, 65, 85))
                cornerRadius = Ui.dp(this@QrActivity, 10).toFloat()
            }
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(topClose, LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 36)))

        val subTv = TextView(this).apply {
            text = "امسح الرمز من الهاتف المتحكم لفتح صفحة الاستوديو"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 13f
            gravity = Gravity.CENTER
        }

        val qrWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = Ui.dp(this@QrActivity, 14).toFloat()
            }
            val p = Ui.dp(this@QrActivity, 10)
            setPadding(p, p, p, p)
        }
        qrImg = ImageView(this)
        val qrPx = Ui.dp(this, 200)
        qrWrap.addView(qrImg, LinearLayout.LayoutParams(qrPx, qrPx))

        urlTv = TextView(this).apply {
            setTextColor(Color.rgb(56, 189, 248))
            textSize = 16.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        infoTv = TextView(this).apply {
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val dexBtn = Button(this).apply {
            text = "عرض على DeX"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(14, 165, 233))
                cornerRadius = Ui.dp(this@QrActivity, 10).toFloat()
            }
            setPadding(Ui.dp(this@QrActivity, 14), Ui.dp(this@QrActivity, 8), Ui.dp(this@QrActivity, 14), Ui.dp(this@QrActivity, 8))
            setOnClickListener {
                val ext = Util.externalDisplay(this@QrActivity)
                if (ext != null) QrOverlayManager.showDexOverlay(this@QrActivity, ext.id)
                else Ui.toast(this@QrActivity, "لا توجد شاشة DeX خارجية متصلة")
            }
        }
        val closeBtn = Button(this).apply {
            text = "إغلاق"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(51, 65, 85))
                cornerRadius = Ui.dp(this@QrActivity, 10).toFloat()
            }
            setPadding(Ui.dp(this@QrActivity, 18), Ui.dp(this@QrActivity, 8), Ui.dp(this@QrActivity, 18), Ui.dp(this@QrActivity, 8))
            setOnClickListener {
                Cfg.firstLaunchDone = true
                finish()
            }
        }
        btnRow.addView(dexBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = Ui.dp(this@QrActivity, 8)
        })
        btnRow.addView(closeBtn)

        card.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(subTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 4)
            bottomMargin = Ui.dp(this@QrActivity, 12)
        })
        card.addView(qrWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = Ui.dp(this@QrActivity, 12)
        })
        card.addView(urlTv)
        card.addView(infoTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(this@QrActivity, 6)
            bottomMargin = Ui.dp(this@QrActivity, 14)
        })
        card.addView(btnRow)

        val sc = ScrollView(this).apply {
            isFillViewport = false
            addView(card)
        }
        val lp = FrameLayout.LayoutParams(Ui.dp(this, 340), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        backdrop.addView(sc, lp)
        setContentView(backdrop)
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
        urlTv.text = "$url\nIP: $ip   ·   Port: $port"
        val srv = if (ServerService.http?.running == true) "السيرفر يعمل" else "جارٍ تشغيل السيرفر..."
        infoTv.text = "$srv  ·  ${st.mode.uppercase()} (D${st.displayId}: ${st.width}×${st.height})"

        if (url != lastUrl) {
            lastUrl = url
            try {
                qrImg.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, 420, 420))
            } catch (_: Exception) {
            }
        }
    }
}
