package com.localdrop.tv

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Screen capture with MediaProjection. The newest picture is kept as a Bitmap;
 * every viewer encodes it to JPEG itself. A still screen produces no new pictures,
 * so it costs (almost) nothing - same idea as the Windows server.
 */
object Screen {
    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    private var handler: Handler? = null
    private var appCtx: Context? = null

    @Volatile var running = false
        private set
    @Volatile var captureDisplayId = Display.DEFAULT_DISPLAY
        private set
    @Volatile var realW = 0
        private set
    @Volatile var realH = 0
        private set
    private var dpi = 320
    @Volatile private var wantW = 1280

    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private var latest: Bitmap? = null
    private var seq = 0

    @Synchronized
    fun start(ctx: Context, code: Int, data: Intent, displayId: Int = Display.DEFAULT_DISPLAY): Boolean {
        stop()
        appCtx = ctx.applicationContext
        captureDisplayId = displayId
        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try {
            mpm.getMediaProjection(code, data)
        } catch (_: Exception) {
            null
        } ?: return false
        val t = HandlerThread("screen-capture")
        t.start()
        val h = Handler(t.looper)
        ht = t
        handler = h
        mp = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                h.post { stop() }
            }
        }, h)
        running = true
        h.post {
            readReal()
            build()
            h.postDelayed(watch, 1000)
        }
        return true
    }

    @Synchronized
    fun stop() {
        if (!running && mp == null) return
        running = false
        handler?.removeCallbacksAndMessages(null)
        try {
            vd?.release()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        val p = mp
        mp = null
        try {
            p?.stop()
        } catch (_: Exception) {
        }
        vd = null
        reader = null
        ht?.quitSafely()
        ht = null
        handler = null
        lock.withLock {
            latest = null
            cond.signalAll()
        }
    }

    /** The phone rotated / the resolution changed: rebuild the capture surface. */
    private val watch: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val w = realW
            val h = realH
            readReal()
            if (w != realW || h != realH) build()
            handler?.postDelayed(this, 1000)
        }
    }

    private fun readReal() {
        val c = appCtx ?: return
        val s = Util.displaySize(c, captureDisplayId)
        realW = s[0]
        realH = s[1]
        dpi = s[2]
    }

    /** A second mirror of the screen drawn into [surface] (the H.264 encoder's input). */
    @Synchronized
    fun createDisplay(w: Int, h: Int, surface: android.view.Surface): VirtualDisplay? {
        val p = mp ?: return null
        return try {
            p.createVirtualDisplay("localdrop-h264", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
        } catch (_: Exception) {
            null
        }
    }

    /** Viewers ask for a picture width (sharper when they zoom in). */
    fun requestWidth(w: Int) {
        val nw = w.coerceIn(320, 1920)
        if (nw == wantW) return
        wantW = nw
        handler?.post { build() }
    }

    /** Runs on the capture thread only. */
    private fun build() {
        val p = mp ?: return
        if (realW <= 0 || realH <= 0) return
        var cw = minOf(wantW, realW)
        cw -= cw % 2
        var ch = (realH.toLong() * cw / realW).toInt()
        ch -= ch % 2
        if (cw < 2 || ch < 2) return
        val old = reader
        val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onImage(it) }, handler)
        val d = vd
        if (d == null) {
            vd = try {
                p.createVirtualDisplay(
                    "localdrop-tv", cw, ch, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
                )
            } catch (_: Exception) {
                null
            }
        } else {
            d.resize(cw, ch, dpi)
            d.surface = r.surface
        }
        reader = r
        try {
            old?.close()
        } catch (_: Exception) {
        }
    }

    private fun onImage(r: ImageReader) {
        if (r !== reader) return
        val img = try {
            r.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val pl = img.planes[0]
            val ps = pl.pixelStride
            val rs = pl.rowStride
            val w = img.width
            val h = img.height
            val bw = w + (rs - ps * w) / ps
            val b = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888)
            b.copyPixelsFromBuffer(pl.buffer)
            val fin = if (bw != w) Bitmap.createBitmap(b, 0, 0, w, h) else b
            lock.withLock {
                latest = fin
                seq++
                cond.signalAll()
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    class Frame(val seq: Int, val bmp: Bitmap)

    fun current(): Frame? = lock.withLock { latest?.let { Frame(seq, it) } }

    /** Waits for a picture newer than [after]; null on timeout. */
    fun next(after: Int, timeoutMs: Long): Frame? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (running && (latest == null || seq == after)) {
            if (left <= 0) return@withLock null
            left = cond.awaitNanos(left)
        }
        latest?.let { Frame(seq, it) }
    }

    fun jpeg(b: Bitmap, quality: Int): ByteArray {
        val bos = ByteArrayOutputStream(64 * 1024)
        b.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), bos)
        return bos.toByteArray()
    }
}
