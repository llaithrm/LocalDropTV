package com.localdrop.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout

/**
 * Compact dialog activity that requests MediaProjection on a target display (Phone or DeX).
 * Uses a visible dialog theme + automatic cancel guard so it can never hang invisibly over the UI.
 */
class ProjectionActivity : Activity() {
    companion object {
        const val EXTRA_DISPLAY = "display_id"
        private const val REQ_PROJ = 101
    }

    private var targetDisplay = Display.DEFAULT_DISPLAY
    private var promptLaunched = false
    private val main = Handler(Looper.getMainLooper())
    private val autoTimeout = Runnable { if (!isFinishing) finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        setFinishOnTouchOutside(true)
        targetDisplay = intent.getIntExtra(EXTRA_DISPLAY, Util.currentDisplayId(this))

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = Ui.dp(this@ProjectionActivity, 18)
            setPadding(p, p, p, p)
            setBackgroundColor(Color.rgb(15, 23, 42))
            addView(Ui.text(this@ProjectionActivity, "طلب إذن بث الشاشة (Display #$targetDisplay)…", 14.5f, Color.WHITE, true))
            addView(Button(this@ProjectionActivity).apply {
                text = "✕ إلغاء"
                isAllCaps = false
                setTextColor(Color.WHITE)
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(this@ProjectionActivity, 10)
            })
        }
        setContentView(box)
        try {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setLayout(Ui.dp(this, 320), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        } catch (_: Exception) {
        }

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            promptLaunched = true
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
            main.postDelayed(autoTimeout, 15_000L)
        } catch (e: Exception) {
            Ui.toast(this, e.message ?: "Screen capture unavailable")
            finish()
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(autoTimeout)
        super.onDestroy()
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        main.removeCallbacks(autoTimeout)
        if (requestCode == REQ_PROJ && resultCode == RESULT_OK && data != null) {
            val did = if (targetDisplay >= 0) targetDisplay else Util.currentDisplayId(this)
            ServerService.start(
                this,
                Intent(this, ServerService::class.java)
                    .setAction(ServerService.ACT_PROJ)
                    .putExtra(ServerService.EXTRA_CODE, resultCode)
                    .putExtra(ServerService.EXTRA_DATA, data)
                    .putExtra(ServerService.EXTRA_DISPLAY, did),
            )
        }
        finish()
    }
}
