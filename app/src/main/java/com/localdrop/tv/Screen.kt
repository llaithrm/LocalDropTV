package com.localdrop.tv

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Module 2: MediaProjection + Root SurfaceControl Dual-Display Capture.
 * Guarantees streaming ALWAYS follows DisplayController.state.displayId (ActiveDisplay):
 *  - When RootBridge supports SurfaceControl (rooted Android 8/9 S8+), captures physical
 *    Display 0 or DeX Display 1+ seamlessly via SurfaceControl.setDisplayLayerStack with
 *    instant zero-prompt switching.
 *  - Otherwise uses MediaProjection launched on the target ActiveDisplay, detecting revocation
 *    or display changes and requesting re-consent cleanly.
 */
object Screen {
    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    private var handler: Handler? = null
    private var appCtx: Context? = null

    private var rootSocket: Socket? = null
    @Volatile private var rootReaderRunning = false

    @Volatile var running = false
        private set
    @Volatile var switching = false
        private set
    @Volatile var mode = "none" // "root_surface_control" | "media_projection" | "none"
        private set
    @Volatile var captureDisplayId = Display.DEFAULT_DISPLAY
        private set
    @Volatile var realW = 0
        private set
    @Volatile var realH = 0
        private set
    @Volatile var revoked = false
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var lastPacketAtMs: Long = 0L
        private set

    private var dpi = 320
    @Volatile private var wantW = 1280

    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private var latestBmp: Bitmap? = null
    private var latestJpeg: ByteArray? = null
    private var latestJpegQ = 0
    private var seq = 0

    @Volatile var onStatusChanged: (() -> Unit)? = null
    @Volatile var onRevokedOrNeedsRegrant: ((Int) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        wantW = Cfg.streamMaxW()
        RootBridge.onCaptureReady = { port ->
            val st = DisplayController.state
            // Only auto-start companion capture if capture isn't already running (never kill healthy MediaProjection!)
            if ((Cfg.useRoot || RootBridge.privMode == "adb") && !running && !RootBridge.rootCaptureFailed) {
                startRootCapture(appCtx ?: ctx, st, port)
            }
        }
        RootBridge.onCaptureError = { err ->
            lastError = err
            Cfg.lastError = "Capture: $err"
            if (mode == "root_surface_control") {
                stopRootCaptureOnly()
                running = false
                mode = "none"
            }
            onStatusChanged?.invoke()
        }
    }

    /** Starts capture automatically using Root or ADB SurfaceControl if available and healthy. */
    fun ensureStartedForActiveDisplay(ctx: Context) {
        appCtx = ctx.applicationContext
        val st = DisplayController.state
        if (RootBridge.alive && RootBridge.supportsSurfaceControl && !RootBridge.rootCaptureFailed && RootBridge.capPort > 0) {
            if (!running) {
                startRootCapture(ctx, st, RootBridge.capPort)
            } else if (mode == "root_surface_control" && captureDisplayId != st.displayId) {
                onDisplayChanged(st)
            } else if (mode == "root_surface_control" && lastPacketAtMs > 0L && System.currentTimeMillis() - lastPacketAtMs > 12_000L) {
                startRootCapture(ctx, st, RootBridge.capPort)
            }
        }
    }

    fun onDisplayChanged(st: DisplayController.State) {
        if (mode == "root_surface_control" && RootBridge.alive && RootBridge.capPort > 0 && !RootBridge.rootCaptureFailed) {
            switching = true
            captureDisplayId = st.displayId
            realW = st.width
            realH = st.height
            dpi = st.dpi
            RootBridge.startCapture(
                st.displayId, st.width, st.height, st.layerStack,
                Cfg.streamMaxW(), Cfg.streamFps(), Cfg.streamJpegQ()
            )
            onStatusChanged?.invoke()
            return
        }
        if (mp != null && captureDisplayId != st.displayId) {
            // Never auto-launch MediaProjectionPermissionActivity onto DeX on display change:
            // Samsung Android 8/9 DeX locks mouse & touch behind system projection consent dialogs.
            // Cleanly stop stale projection and let the user tap Start Screen manually on the phone if non-root.
            stopProjectionOnly()
            switching = false
            lastError = "Display changed to ${st.displayId}; tap Start Screen on phone if non-root"
            BlackBox.bump("screen.mp_stop")
            BlackBox.record("STATE", "SCREEN", "Stopped MediaProjection on display change", "newDisplay" to st.displayId)
            onRevokedOrNeedsRegrant?.invoke(st.displayId)
            onStatusChanged?.invoke()
        }
    }

    fun applyQuality() {
        val nw = Cfg.streamMaxW()
        wantW = nw
        if (!running) return
        if (mode == "root_surface_control" && RootBridge.alive) {
            val st = DisplayController.state
            RootBridge.startCapture(
                st.displayId, st.width, st.height, st.layerStack,
                nw, Cfg.streamFps(), Cfg.streamJpegQ()
            )
        } else {
            handler?.post { build() }
        }
    }

    // ------------------------------------------------------------------ Root SurfaceControl capture
    @Synchronized
    fun startRootCapture(ctx: Context, st: DisplayController.State, port: Int): Boolean {
        stopProjectionOnly()
        stopRootCaptureOnly()
        appCtx = ctx.applicationContext
        captureDisplayId = st.displayId
        realW = st.width
        realH = st.height
        dpi = st.dpi
        wantW = Cfg.streamMaxW()
        revoked = false
        lastError = ""
        mode = "root_surface_control"
        running = true
        lastPacketAtMs = System.currentTimeMillis()
        rootReaderRunning = true
        BlackBox.bump("screen.root_start")
        BlackBox.record("STATE", "SCREEN", "Starting Companion SurfaceControl capture", "privMode" to RootBridge.privMode, "display" to st.displayId, "size" to "${st.width}x${st.height}", "port" to port)

        thread(isDaemon = true, name = "screen-root-reader") {
            try {
                val sock = Socket("127.0.0.1", port)
                sock.tcpNoDelay = true
                sock.soTimeout = 0 // never disconnect an idle screen on read timeout
                rootSocket = sock
                val dis = DataInputStream(BufferedInputStream(sock.getInputStream(), 128 * 1024))
                while (rootReaderRunning && running && mode == "root_surface_control") {
                    val len = dis.readInt()
                    lastPacketAtMs = System.currentTimeMillis()
                    if (len == 0) continue // keepalive heartbeat from RootDaemon
                    val rw = dis.readInt()
                    val rh = dis.readInt()
                    val cw = dis.readInt()
                    val ch = dis.readInt()
                    val did = dis.readInt()
                    if (len < 0 || len > 16 * 1024 * 1024) break
                    val buf = ByteArray(len)
                    dis.readFully(buf)
                    realW = rw.coerceAtLeast(1)
                    realH = rh.coerceAtLeast(1)
                    captureDisplayId = did
                    switching = false
                    lock.withLock {
                        latestJpeg = buf
                        latestJpegQ = Cfg.streamJpegQ()
                        latestBmp = null // decode lazily when Bitmap needed
                        seq++
                        cond.signalAll()
                    }
                    val unused = cw + ch
                }
            } catch (e: Exception) {
                if (rootReaderRunning) {
                    lastError = "Root capture socket closed: ${e.message}"
                }
            } finally {
                stopRootCaptureOnly()
                if (mp == null) {
                    running = false
                    mode = "none"
                }
                onStatusChanged?.invoke()
            }
        }

        RootBridge.startCapture(
            st.displayId, st.width, st.height, st.layerStack,
            wantW, Cfg.streamFps(), Cfg.streamJpegQ()
        )
        onStatusChanged?.invoke()
        return true
    }

    private fun stopRootCaptureOnly() {
        rootReaderRunning = false
        try { RootBridge.stopCapture() } catch (_: Exception) {}
        try { rootSocket?.close() } catch (_: Exception) {}
        rootSocket = null
    }

    // ------------------------------------------------------------------ MediaProjection capture
    @Synchronized
    fun start(ctx: Context, code: Int, data: Intent, displayId: Int = DisplayController.state.displayId): Boolean {
        stop()
        appCtx = ctx.applicationContext
        captureDisplayId = displayId
        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            lastError = "MediaProjection init failed: ${e.message}"
            Cfg.lastError = lastError
            null
        } ?: return false
        val t = HandlerThread("screen-capture")
        t.start()
        val h = Handler(t.looper)
        ht = t
        handler = h
        mp = p
        revoked = false
        lastError = ""
        mode = "media_projection"
        wantW = Cfg.streamMaxW()
        BlackBox.bump("screen.mp_start")
        BlackBox.record("STATE", "SCREEN", "Started MediaProjection capture", "display" to displayId)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                h.post {
                    val wasRunning = running
                    stopProjectionOnly()
                    if (mode == "media_projection") {
                        running = false
                        mode = "none"
                    }
                    if (wasRunning) {
                        revoked = true
                        lastError = "MediaProjection stopped or revoked"
                        Cfg.lastError = lastError
                        BlackBox.bump("screen.mp_stop")
                        BlackBox.record("W", "SCREEN", "MediaProjection stopped/revoked")
                        onStatusChanged?.invoke()
                        onRevokedOrNeedsRegrant?.invoke(DisplayController.state.displayId)
                    }
                }
            }
        }, h)
        running = true
        switching = false
        h.post {
            readReal()
            build()
            h.postDelayed(watch, 1000)
        }
        onStatusChanged?.invoke()
        return true
    }

    @Synchronized
    private fun stopProjectionOnly() {
        handler?.removeCallbacksAndMessages(null)
        try { vd?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        val p = mp
        mp = null
        try { p?.stop() } catch (_: Exception) {}
        vd = null
        reader = null
        ht?.quitSafely()
        ht = null
        handler = null
    }

    @Synchronized
    fun stop() {
        stopRootCaptureOnly()
        stopProjectionOnly()
        running = false
        mode = "none"
        lock.withLock {
            latestBmp = null
            latestJpeg = null
            cond.signalAll()
        }
        onStatusChanged?.invoke()
    }

    private val watch: Runnable = object : Runnable {
        override fun run() {
            if (!running || mode != "media_projection") return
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

    @Synchronized
    fun createDisplay(w: Int, h: Int, surface: android.view.Surface): VirtualDisplay? {
        if (mode != "media_projection") return null
        val p = mp ?: return null
        return try {
            p.createVirtualDisplay("localdrop-h264", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
        } catch (_: Exception) {
            null
        }
    }

    fun requestWidth(w: Int) {
        val nw = w.coerceIn(320, 1920)
        if (nw == wantW) return
        wantW = nw
        if (mode == "root_surface_control" && RootBridge.alive) {
            val st = DisplayController.state
            RootBridge.startCapture(st.displayId, st.width, st.height, st.layerStack, nw, Cfg.streamFps(), Cfg.streamJpegQ())
        } else {
            handler?.post { build() }
        }
    }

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
            } catch (e: Exception) {
                lastError = "createVirtualDisplay failed: ${e.message}"
                Cfg.lastError = lastError
                null
            }
        } else {
            d.resize(cw, ch, dpi)
            d.surface = r.surface
        }
        reader = r
        try { old?.close() } catch (_: Exception) {}
    }

    private fun onImage(r: ImageReader) {
        if (r !== reader) return
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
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
                latestBmp = fin
                latestJpeg = null
                seq++
                cond.signalAll()
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    class Frame(val seq: Int, val bmp: Bitmap, val rawJpeg: ByteArray? = null, val rawQ: Int = 0)

    private fun materializeFrame(): Frame? {
        val s = seq
        var b = latestBmp
        val j = latestJpeg
        if (b == null && j != null) {
            b = BitmapFactory.decodeByteArray(j, 0, j.size) ?: return null
            latestBmp = b
        }
        val bmpNonNull = b ?: return null
        return Frame(s, bmpNonNull, j, latestJpegQ)
    }

    fun current(): Frame? = lock.withLock { materializeFrame() }

    /** Waits for a picture newer than [after]; null on timeout. */
    fun next(after: Int, timeoutMs: Long): Frame? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (running && ((latestBmp == null && latestJpeg == null) || seq == after)) {
            if (left <= 0) return@withLock null
            left = cond.awaitNanos(left)
        }
        materializeFrame()
    }

    fun jpeg(f: Frame, quality: Int): ByteArray {
        val rj = f.rawJpeg
        if (rj != null && Math.abs(f.rawQ - quality) <= 15) return rj
        return jpeg(f.bmp, quality)
    }

    fun jpeg(b: Bitmap, quality: Int): ByteArray {
        val bos = ByteArrayOutputStream(64 * 1024)
        b.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), bos)
        return bos.toByteArray()
    }
}
