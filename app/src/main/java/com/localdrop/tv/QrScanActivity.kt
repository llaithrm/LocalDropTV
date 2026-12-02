package com.localdrop.tv

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ResultPoint
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import java.util.EnumMap
import java.util.concurrent.Executors

/**
 * Crash-proof QR scanner:
 * - Requests CAMERA permission at runtime and probes CameraManager first.
 * - Catches hardware/camera errors cleanly without crashing the app process (or InputService).
 * - Always offers "Pick QR Image from Gallery" (offline decode) and "Enter IP manually".
 */
class QrScanActivity : Activity() {
    companion object {
        const val EXTRA_RESULT = "qr_result"
        const val EXTRA_MANUAL = "qr_manual"
        private const val REQ_CAM = 301
        private const val REQ_IMG = 302
    }

    private val bg = Executors.newSingleThreadExecutor()
    private var scanner: DecoratedBarcodeView? = null
    private lateinit var previewBox: FrameLayout
    private lateinit var fallbackBox: LinearLayout
    private lateinit var fallbackMsg: TextView
    private var torchOn = false
    private var cameraAllowed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        startCameraFlow()
    }

    override fun onDestroy() {
        safePause()
        bg.shutdownNow()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (cameraAllowed && scanner != null && fallbackBox.visibility != View.VISIBLE) {
            safeResume()
        }
    }

    override fun onPause() {
        safePause()
        super.onPause()
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL

        val head = Ui.hbox(this)
        head.setBackgroundColor(Ui.CARD)
        head.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        head.addView(Ui.button(this, "\u2715", Ui.CARD2) { finish() })
        val title = Ui.text(this, getString(R.string.dev_qr), 17f, Ui.TEXT, true)
        title.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), 0)
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.button(this, getString(R.string.qr_torch), Ui.CARD2) { toggleTorch() })
        root.addView(head)

        previewBox = FrameLayout(this)
        previewBox.setBackgroundColor(Color.BLACK)

        fallbackBox = Ui.vbox(this, 24)
        fallbackBox.gravity = Gravity.CENTER
        fallbackBox.setBackgroundColor(Ui.BG)
        val icon = Ui.text(this, "\uD83D\uDCF7", 44f, Ui.AMBER)
        icon.gravity = Gravity.CENTER
        fallbackBox.addView(icon)
        fallbackMsg = Ui.text(this, getString(R.string.qr_cam_unavailable), 15f, Ui.TEXT, true)
        fallbackMsg.gravity = Gravity.CENTER
        fallbackBox.addView(fallbackMsg)
        val hint = Ui.text(this, getString(R.string.qr_fallback_hint), 13f, Ui.MUTED)
        hint.gravity = Gravity.CENTER
        fallbackBox.addView(hint)
        fallbackBox.addView(Ui.full(Ui.button(this, getString(R.string.qr_pick_image), Ui.ACCENT) { pickImage() }, 10))
        fallbackBox.addView(Ui.full(Ui.button(this, getString(R.string.dev_manual), Ui.CARD2) { openManual() }, 6))
        fallbackBox.addView(Ui.full(Ui.button(this, getString(R.string.qr_retry_cam), Ui.CARD2) { startCameraFlow() }, 6))
        fallbackBox.visibility = View.GONE
        previewBox.addView(fallbackBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        root.addView(previewBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = Ui.hbox(this)
        bar.setBackgroundColor(Ui.CARD)
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10))
        bar.addView(Ui.weight(Ui.button(this, getString(R.string.qr_pick_image), Ui.ACCENT) { pickImage() }))
        bar.addView(Ui.weight(Ui.button(this, getString(R.string.dev_manual), Ui.CARD2) { openManual() }))
        root.addView(bar)

        setContentView(root)
    }

    private fun showFallback(msg: String) {
        Ui.main.post {
            safePause()
            scanner?.visibility = View.GONE
            fallbackMsg.text = msg
            fallbackBox.visibility = View.VISIBLE
        }
    }

    private fun hasWorkingCamera(): Boolean {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) return false
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    private fun startCameraFlow() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAM)
            return
        }
        cameraAllowed = true
        if (!hasWorkingCamera()) {
            showFallback(getString(R.string.qr_cam_unavailable))
            return
        }
        try {
            if (scanner == null) {
                val sv = DecoratedBarcodeView(this)
                sv.setStatusText(getString(R.string.dev_qr_prompt))
                sv.barcodeView.addStateListener(object : CameraPreview.StateListener {
                    override fun previewSized() {}
                    override fun previewStarted() {}
                    override fun previewStopped() {}
                    override fun cameraClosed() {}
                    override fun cameraError(error: Exception) {
                        showFallback(getString(R.string.qr_cam_failed, error.localizedMessage ?: ""))
                    }
                })
                previewBox.addView(sv, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                scanner = sv
            }
            fallbackBox.visibility = View.GONE
            scanner?.visibility = View.VISIBLE
            safeResume()
        } catch (e: Exception) {
            showFallback(getString(R.string.qr_cam_failed, e.localizedMessage ?: e.toString()))
        }
    }

    private fun safeResume() {
        val sv = scanner ?: return
        try {
            sv.resume()
            sv.decodeSingle(object : BarcodeCallback {
                override fun barcodeResult(result: BarcodeResult?) {
                    val txt = result?.text?.trim() ?: return
                    if (txt.isNotEmpty()) {
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, txt))
                        finish()
                    }
                }

                override fun possibleResultPoints(resultPoints: List<ResultPoint>?) {}
            })
        } catch (e: Exception) {
            showFallback(getString(R.string.qr_cam_failed, e.localizedMessage ?: e.toString()))
        }
    }

    private fun safePause() {
        try {
            scanner?.pause()
        } catch (_: Exception) {
        }
    }

    private fun toggleTorch() {
        val sv = scanner ?: return
        try {
            if (torchOn) sv.setTorchOff() else sv.setTorchOn()
            torchOn = !torchOn
        } catch (_: Exception) {
            Ui.toast(this, getString(R.string.qr_cam_unavailable))
        }
    }

    private fun openManual() {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_MANUAL, true))
        finish()
    }

    private fun pickImage() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(i, getString(R.string.qr_pick_image)), REQ_IMG)
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAM) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCameraFlow()
            } else {
                showFallback(getString(R.string.qr_cam_denied))
            }
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMG && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            bg.execute {
                val txt = decodeQrFromUri(uri)
                Ui.main.post {
                    if (txt != null) {
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, txt))
                        finish()
                    } else {
                        Ui.toast(this, getString(R.string.qr_img_none))
                    }
                }
            }
        }
    }

    private fun decodeQrFromUri(uri: Uri): String? {
        var bmp: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > 1400 || opts.outHeight / sample > 1400) sample *= 2
            val opts2 = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts2) } ?: return null
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val src = RGBLuminanceSource(w, h, px)
            val bin = BinaryBitmap(HybridBinarizer(src))
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
            hints[DecodeHintType.TRY_HARDER] = true
            hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
            MultiFormatReader().decode(bin, hints).text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        } finally {
            bmp?.recycle()
        }
    }
}
