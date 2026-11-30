package com.localdrop.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where the remote picture sits inside the view: fit to the view, then zoom / pan. */
class Viewport {
    var cw = 0
    var ch = 0
    var vw = 1
    var vh = 1
    var zoom = 1f
    var panX = 0f
    var panY = 0f

    fun rect(): RectF {
        if (cw <= 0 || ch <= 0) return RectF(0f, 0f, vw.toFloat(), vh.toFloat())
        val s = minOf(vw.toFloat() / cw, vh.toFloat() / ch) * zoom
        val w = cw * s
        val h = ch * s
        // keep the picture on screen: centred when smaller than the view, edges clamped when larger
        val maxPx = if (w > vw) (w - vw) / 2 else 0f
        val maxPy = if (h > vh) (h - vh) / 2 else 0f
        panX = panX.coerceIn(-maxPx, maxPx)
        panY = panY.coerceIn(-maxPy, maxPy)
        val l = (vw - w) / 2 + panX
        val t = (vh - h) / 2 + panY
        return RectF(l, t, l + w, t + h)
    }

    /** View point -> remote screen point (0..1). */
    fun norm(x: Float, y: Float): FloatArray {
        val r = rect()
        return floatArrayOf(((x - r.left) / r.width()).coerceIn(0f, 1f), ((y - r.top) / r.height()).coerceIn(0f, 1f))
    }

    /** Pinch: scale by [f] around view point (fx, fy). */
    fun zoomBy(f: Float, fx: Float, fy: Float) {
        val old = zoom
        zoom = (zoom * f).coerceIn(1f, 6f)
        val k = zoom / old
        val cx = vw / 2f + panX
        val cy = vh / 2f + panY
        panX = (fx + (cx - fx) * k) - vw / 2f
        panY = (fy + (cy - fy) * k) - vh / 2f
    }

    fun reset() {
        zoom = 1f
        panX = 0f
        panY = 0f
    }
}

/** Draws the JPEG stream (fallback when H.264 is not available, e.g. a Windows PC). */
class FrameView(ctx: Context, private val vp: Viewport) : View(ctx) {
    @Volatile var frame: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val f = frame ?: return
        c.drawBitmap(f, null, vp.rect(), paint)
    }

    private var canvas: Canvas? = null

    /** Applies one screen-ws message (rects of JPEG tiles). Returns true when drawn. Reader thread. */
    fun apply(msg: ByteArray): Boolean {
        if (msg.size < 8 || msg[0].toInt() != 1) return false
        val bb = ByteBuffer.wrap(msg).order(ByteOrder.LITTLE_ENDIAN)
        bb.get()
        val fw = bb.short.toInt() and 0xffff
        val fh = bb.short.toInt() and 0xffff
        val n = bb.short.toInt() and 0xffff
        bb.get()
        var cur = frame
        if (cur == null || cur.width != fw || cur.height != fh) {
            cur = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
            canvas = Canvas(cur)
        }
        val cv = canvas ?: Canvas(cur).also { canvas = it }
        val rects = ArrayList<IntArray>()
        for (i in 0 until n) {
            rects.add(intArrayOf(bb.short.toInt() and 0xffff, bb.short.toInt() and 0xffff,
                bb.short.toInt() and 0xffff, bb.short.toInt() and 0xffff, bb.int))
        }
        var off = bb.position()
        val opts = BitmapFactory.Options()
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888
        for (r in rects) {
            val len = r[4]
            if (off + len > msg.size) break
            val tile = BitmapFactory.decodeByteArray(msg, off, len, opts)
            off += len
            if (tile != null) {
                cv.drawBitmap(tile, r[0].toFloat(), r[1].toFloat(), null)
                tile.recycle()
            }
        }
        vp.cw = fw
        vp.ch = fh
        frame = cur
        postInvalidate()
        return true
    }
}

/** Draws the remote mouse cursor (mouse mode) on top of the picture. */
class CursorOverlay(ctx: Context, private val vp: Viewport) : View(ctx) {
    @Volatile var cx = 0.5f
    @Volatile var cy = 0.5f
    @Volatile var show = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = Color.WHITE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).also {
        it.color = Color.BLACK
        it.style = Paint.Style.STROKE
        it.strokeWidth = 2.5f
    }
    private val arrow = Path()

    override fun onDraw(c: Canvas) {
        if (!show) return
        val r = vp.rect()
        val x = r.left + cx * r.width()
        val y = r.top + cy * r.height()
        val s = resources.displayMetrics.density * 1.1f
        arrow.reset()
        arrow.moveTo(x, y)
        arrow.lineTo(x, y + 20 * s)
        arrow.lineTo(x + 5 * s, y + 15 * s)
        arrow.lineTo(x + 9 * s, y + 23 * s)
        arrow.lineTo(x + 12 * s, y + 21.5f * s)
        arrow.lineTo(x + 8 * s, y + 14 * s)
        arrow.lineTo(x + 14 * s, y + 14 * s)
        arrow.close()
        c.drawPath(arrow, fill)
        c.drawPath(arrow, edge)
    }
}

/** Hardware H.264 decoder that renders straight onto a Surface (lowest latency path). */
class H264Decoder(private val surface: Surface, private val needKey: () -> Unit, private val onSize: (Int, Int) -> Unit) {
    private var codec: MediaCodec? = null
    private var w = 0
    private var h = 0
    @Volatile private var running = false
    private var outThread: Thread? = null
    private var waitKey = true
    @Volatile var frames = 0
        private set
    @Volatile var failed = false
        private set

    /** One packet from the h264-ws stream. Reader thread. */
    fun onPacket(msg: ByteArray) {
        if (msg.size < 6 || msg[0].toInt() != 2) return
        val bb = ByteBuffer.wrap(msg).order(ByteOrder.LITTLE_ENDIAN)
        bb.get()
        val pw = bb.short.toInt() and 0xffff
        val ph = bb.short.toInt() and 0xffff
        val flags = bb.get().toInt()
        val len = msg.size - 6
        val config = (flags and 1) != 0
        val key = (flags and 2) != 0
        if (config) {
            start(pw, ph, msg, 6, len)
            return
        }
        val c = codec
        if (c == null) {
            needKey()
            return
        }
        if (waitKey && !key) return
        waitKey = false
        try {
            val idx = c.dequeueInputBuffer(30_000)
            if (idx < 0) {
                waitKey = true
                needKey()
                return
            }
            val ib = c.getInputBuffer(idx) ?: return
            ib.clear()
            ib.put(msg, 6, len)
            c.queueInputBuffer(idx, 0, len, System.nanoTime() / 1000, 0)
        } catch (_: Exception) {
            restartLater()
        }
    }

    private fun restartLater() {
        release()
        waitKey = true
        needKey()
    }

    private fun start(pw: Int, ph: Int, cfg: ByteArray, off: Int, len: Int) {
        release()
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, pw, ph)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg, off, len).slice())
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(fmt, surface, null, 0)
            c.start()
            codec = c
            w = pw
            h = ph
            waitKey = true
            running = true
            onSize(pw, ph)
            val t = Thread({ drain(c) }, "h264-out")
            t.isDaemon = true
            outThread = t
            t.start()
        } catch (e: Exception) {
            failed = true
            release()
        }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running && codec === c) {
                val idx = c.dequeueOutputBuffer(info, 20_000)
                if (idx >= 0) {
                    c.releaseOutputBuffer(idx, true)
                    frames++
                }
            }
        } catch (_: Exception) {
        }
    }

    fun release() {
        running = false
        val c = codec
        codec = null
        try {
            outThread?.join(200)
        } catch (_: Exception) {
        }
        outThread = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
    }
}
