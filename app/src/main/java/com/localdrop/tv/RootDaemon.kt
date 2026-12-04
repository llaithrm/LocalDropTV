package com.localdrop.tv

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.input.InputManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Privileged root companion daemon launched via `su` + `app_process`.
 * Runs as uid=0 in a single persistent OS process (zero per-tap su fork overhead):
 * 1) Injects MotionEvent / KeyEvent via hidden InputManager.injectInputEvent() with
 *    reflected InputEvent.setDisplayId(activeDisplayId) (Android 8/9 compatible).
 * 2) Captures ANY display (Display 0 Phone or Display 1+ DeX) via hidden SurfaceControl
 *    (createDisplay + setDisplayLayerStack + setDisplayProjection) and streams frames over
 *    loopback 127.0.0.1 to Screen.kt without needing MediaProjection re-prompts on switch.
 */
object RootDaemon {
    private var inputMgr: InputManager? = null
    private var injectMethod: Method? = null
    private var setDisplayIdMethod: Method? = null

    private var dmgInst: Any? = null
    private var getDisplayInfoMethod: Method? = null

    private var scCreateDisplay: Method? = null
    private var scDestroyDisplay: Method? = null
    private var scOpenTx: Method? = null
    private var scCloseTx: Method? = null
    private var scSetSurface: Method? = null
    private var scSetLayerStack: Method? = null
    private var scSetProjection: Method? = null

    private val outLock = Any()
    @Volatile private var ctrlWriter: java.io.BufferedWriter? = null
    @Volatile private var ctrlSock: Socket? = null

    // SurfaceControl capture state
    private var capThread: HandlerThread? = null
    private var capHandler: Handler? = null
    private var capToken: IBinder? = null
    private var capReader: ImageReader? = null
    private var capSocketServer: ServerSocket? = null
    @Volatile private var capClientOut: DataOutputStream? = null
    @Volatile private var capDisplayId = -1
    @Volatile private var capRealW = 1080
    @Volatile private var capRealH = 1920
    @Volatile private var capMaxW = 1280
    @Volatile private var capFps = 25
    @Volatile private var capQ = 68
    @Volatile private var lastFrameNs = 0L

    private val inputLock = Any()
    private var touchDownTime = 0L
    private var touchLastMs = 0L
    private var touchLastX = 0f
    private var touchLastY = 0f
    private var touchLastDid = 0

    private var mouseDownTime = 0L
    private var mouseLastMs = 0L
    private var mouseLastX = 0f
    private var mouseLastY = 0f
    private var mouseLastDid = 0

    private fun emit(obj: JSONObject) {
        synchronized(outLock) {
            try {
                val cw = ctrlWriter
                if (cw != null) {
                    cw.write(obj.toString())
                    cw.write('\n'.code)
                    cw.flush()
                } else {
                    System.out.println(obj.toString())
                    System.out.flush()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun initReflection(): Pair<Boolean, String> {
        var err = ""
        try {
            val imCls = InputManager::class.java
            val getInst = imCls.getMethod("getInstance")
            inputMgr = getInst.invoke(null) as InputManager
            injectMethod = imCls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        } catch (t: Throwable) {
            err += "InputManager: $t; "
        }
        try {
            setDisplayIdMethod = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        } catch (t: Throwable) {
            setDisplayIdMethod = try {
                MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            } catch (t2: Throwable) {
                err += "setDisplayId unavailable: $t2; "
                null
            }
        }
        try {
            val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
            dmgInst = dmgCls.getMethod("getInstance").invoke(null)
            getDisplayInfoMethod = dmgCls.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
        } catch (t: Throwable) {
            err += "DisplayManagerGlobal: $t; "
        }
        try {
            val scCls = Class.forName("android.view.SurfaceControl")
            scCreateDisplay = scCls.getMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
            scDestroyDisplay = scCls.getMethod("destroyDisplay", IBinder::class.java)
            scOpenTx = scCls.getMethod("openTransaction")
            scCloseTx = scCls.getMethod("closeTransaction")
            scSetSurface = scCls.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
            scSetLayerStack = scCls.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.javaPrimitiveType)
            scSetProjection = scCls.getMethod(
                "setDisplayProjection",
                IBinder::class.java,
                Int::class.javaPrimitiveType,
                Rect::class.java,
                Rect::class.java,
            )
        } catch (t: Throwable) {
            err += "SurfaceControl: $t; "
        }
        val ok = inputMgr != null && injectMethod != null
        return ok to err.trim()
    }

    private fun startCapSocket(): Int {
        return try {
            val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            capSocketServer = ss
            val port = ss.localPort
            thread(isDaemon = true, name = "root-cap-accept") {
                while (!ss.isClosed) {
                    try {
                        val s: Socket = ss.accept()
                        s.tcpNoDelay = true
                        s.sendBufferSize = 256 * 1024
                        try { capClientOut?.close() } catch (_: Throwable) {}
                        val dos = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 65536))
                        capClientOut = dos
                        // Keepalive thread sends len=0 header every 4s so idle screens never timeout
                        thread(isDaemon = true, name = "root-cap-ka") {
                            try {
                                while (capClientOut === dos && !ss.isClosed) {
                                    Thread.sleep(4000)
                                    if (capClientOut !== dos) break
                                    synchronized(dos) {
                                        dos.writeInt(0)
                                        dos.flush()
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    } catch (_: Throwable) {
                        if (ss.isClosed) break
                    }
                }
            }
            port
        } catch (_: Throwable) {
            0
        }
    }

    private fun injectEvent(ev: InputEvent, displayId: Int): Pair<Boolean, String> {
        val im = inputMgr ?: return false to "no_input_manager"
        val m = injectMethod ?: return false to "no_inject_method"
        if (displayId >= 0) {
            val dm = setDisplayIdMethod
            if (dm != null) {
                try {
                    dm.invoke(ev, displayId)
                } catch (t: Throwable) {
                    return false to "setDisplayId_err: ${t.cause ?: t}"
                }
            } else if (displayId != 0) {
                return false to "setDisplayId_unsupported_on_rom"
            }
        }
        return try {
            val ok = (m.invoke(im, ev, 0) as? Boolean) ?: false
            if (ok) true to "" else false to "inject_returned_false_display_$displayId"
        } catch (t: Throwable) {
            false to "inject_exc: ${t.cause ?: t}"
        }
    }

    private fun buildMotion(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        source: Int,
        toolType: Int,
        buttonState: Int,
        vscroll: Float = 0f,
        hscroll: Float = 0f,
    ): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            this.toolType = toolType
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_SCROLL) 0f else 1f
            size = 1f
            if (action == MotionEvent.ACTION_SCROLL) {
                setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll)
                setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll)
            }
        })
        @Suppress("DEPRECATION")
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            0,
            buttonState,
            1f,
            1f,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            source,
            0,
        )
    }

    private fun releaseStuckInputs(force: Boolean) {
        val now = SystemClock.uptimeMillis()
        var relTouch: Triple<Long, FloatArray, Int>? = null
        var relMouse: Triple<Long, FloatArray, Int>? = null
        synchronized(inputLock) {
            if (touchDownTime > 0L && (force || now - touchLastMs > 2500L)) {
                relTouch = Triple(touchDownTime, floatArrayOf(touchLastX, touchLastY), touchLastDid)
                touchDownTime = 0L
            }
            if (mouseDownTime > 0L && (force || now - mouseLastMs > 2500L)) {
                relMouse = Triple(mouseDownTime, floatArrayOf(mouseLastX, mouseLastY), mouseLastDid)
                mouseDownTime = 0L
            }
        }
        relTouch?.let { (dt, pt, did) ->
            val ev = buildMotion(dt, now, MotionEvent.ACTION_CANCEL, pt[0], pt[1], InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0)
            try { injectEvent(ev, did) } finally { ev.recycle() }
        }
        relMouse?.let { (dt, pt, did) ->
            val cEv = buildMotion(dt, now, MotionEvent.ACTION_CANCEL, pt[0], pt[1], InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0)
            try { injectEvent(cEv, did) } finally { cEv.recycle() }
            val hEv = buildMotion(now, now, MotionEvent.ACTION_HOVER_MOVE, pt[0], pt[1], InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0)
            try { injectEvent(hEv, did) } finally { hEv.recycle() }
        }
        if (!force && (relTouch != null || relMouse != null)) {
            emit(JSONObject()
                .put("type", "pointer_wd")
                .put("touch", relTouch != null)
                .put("mouse", relMouse != null))
        }
    }

    private fun handleTouch(d: JSONObject): Pair<Boolean, String> {
        val did = d.optInt("display", 0)
        val x = d.optDouble("x", 0.0).toFloat()
        val y = d.optDouble("y", 0.0).toFloat()
        val phase = d.optString("phase", "tap")
        val t = SystemClock.uptimeMillis()

        fun injectAction(act: Int, dt: Long): Pair<Boolean, String> {
            val ev = buildMotion(dt, SystemClock.uptimeMillis(), act, x, y, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0)
            return try {
                injectEvent(ev, did)
            } finally {
                ev.recycle()
            }
        }

        return when (phase) {
            "down" -> {
                var stale: Triple<Long, FloatArray, Int>? = null
                synchronized(inputLock) {
                    if (touchDownTime > 0L) {
                        stale = Triple(touchDownTime, floatArrayOf(touchLastX, touchLastY), touchLastDid)
                    }
                    touchDownTime = t
                    touchLastMs = t
                    touchLastX = x
                    touchLastY = y
                    touchLastDid = did
                }
                stale?.let { (dt, pt, sd) ->
                    val ce = buildMotion(dt, t, MotionEvent.ACTION_CANCEL, pt[0], pt[1], InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0)
                    try { injectEvent(ce, sd) } finally { ce.recycle() }
                }
                val r = injectAction(MotionEvent.ACTION_DOWN, t)
                if (!r.first) synchronized(inputLock) { if (touchDownTime == t) touchDownTime = 0L }
                r
            }
            "move" -> {
                val dt = synchronized(inputLock) {
                    if (touchDownTime > 0L) {
                        touchLastMs = t
                        touchLastX = x
                        touchLastY = y
                        touchLastDid = did
                        touchDownTime
                    } else 0L
                }
                if (dt <= 0L) return true to ""
                injectAction(MotionEvent.ACTION_MOVE, dt)
            }
            "up", "cancel" -> {
                val dt = synchronized(inputLock) {
                    val prev = touchDownTime
                    touchDownTime = 0L
                    prev
                }
                if (dt <= 0L) return true to ""
                injectAction(if (phase == "cancel") MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, dt)
            }
            "long" -> {
                releaseStuckInputs(force = true)
                val r1 = injectAction(MotionEvent.ACTION_DOWN, t)
                if (!r1.first) return r1
                try {
                    try { Thread.sleep(620) } catch (_: InterruptedException) {}
                } finally {
                    injectAction(MotionEvent.ACTION_UP, t)
                }
                true to ""
            }
            else -> {
                releaseStuckInputs(force = true)
                val r1 = injectAction(MotionEvent.ACTION_DOWN, t)
                if (!r1.first) return r1
                var r2: Pair<Boolean, String> = true to ""
                try {
                    try { Thread.sleep(25) } catch (_: InterruptedException) {}
                } finally {
                    r2 = injectAction(MotionEvent.ACTION_UP, t)
                }
                r2
            }
        }
    }

    private fun handleMouse(d: JSONObject): Pair<Boolean, String> {
        val did = d.optInt("display", 0)
        val x = d.optDouble("x", 0.0).toFloat()
        val y = d.optDouble("y", 0.0).toFloat()
        val type = d.optString("type", "hover")
        val t = SystemClock.uptimeMillis()

        fun injectM(act: Int, dt: Long, btns: Int, vs: Float = 0f, hs: Float = 0f): Pair<Boolean, String> {
            val ev = buildMotion(dt, SystemClock.uptimeMillis(), act, x, y, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, btns, vs, hs)
            return try {
                injectEvent(ev, did)
            } finally {
                ev.recycle()
            }
        }

        return when (type) {
            "hover" -> injectM(MotionEvent.ACTION_HOVER_MOVE, t, 0)
            "down" -> {
                var stale: Triple<Long, FloatArray, Int>? = null
                synchronized(inputLock) {
                    if (mouseDownTime > 0L) {
                        stale = Triple(mouseDownTime, floatArrayOf(mouseLastX, mouseLastY), mouseLastDid)
                    }
                    mouseDownTime = t
                    mouseLastMs = t
                    mouseLastX = x
                    mouseLastY = y
                    mouseLastDid = did
                }
                stale?.let { (dt, pt, sd) ->
                    val ce = buildMotion(dt, t, MotionEvent.ACTION_CANCEL, pt[0], pt[1], InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0)
                    try { injectEvent(ce, sd) } finally { ce.recycle() }
                }
                val r = injectM(MotionEvent.ACTION_DOWN, t, MotionEvent.BUTTON_PRIMARY)
                if (!r.first) synchronized(inputLock) { if (mouseDownTime == t) mouseDownTime = 0L }
                r
            }
            "move" -> {
                val dt = synchronized(inputLock) {
                    if (mouseDownTime > 0L) {
                        mouseLastMs = t
                        mouseLastX = x
                        mouseLastY = y
                        mouseLastDid = did
                        mouseDownTime
                    } else 0L
                }
                if (dt <= 0L) return injectM(MotionEvent.ACTION_HOVER_MOVE, t, 0)
                injectM(MotionEvent.ACTION_MOVE, dt, MotionEvent.BUTTON_PRIMARY)
            }
            "up" -> {
                val dt = synchronized(inputLock) {
                    val prev = mouseDownTime
                    mouseDownTime = 0L
                    prev
                }
                if (dt <= 0L) return injectM(MotionEvent.ACTION_HOVER_MOVE, SystemClock.uptimeMillis(), 0)
                val r = injectM(MotionEvent.ACTION_UP, dt, 0)
                injectM(MotionEvent.ACTION_HOVER_MOVE, SystemClock.uptimeMillis(), 0)
                r
            }
            "rclick" -> {
                releaseStuckInputs(force = true)
                val r1 = injectM(MotionEvent.ACTION_DOWN, t, MotionEvent.BUTTON_SECONDARY)
                if (!r1.first) return r1
                var r2: Pair<Boolean, String> = true to ""
                try {
                    try { Thread.sleep(40) } catch (_: InterruptedException) {}
                } finally {
                    r2 = injectM(MotionEvent.ACTION_UP, t, 0)
                    injectM(MotionEvent.ACTION_HOVER_MOVE, SystemClock.uptimeMillis(), 0)
                }
                r2
            }
            "scroll" -> {
                val vs = d.optDouble("vscroll", 0.0).toFloat()
                val hs = d.optDouble("hscroll", 0.0).toFloat()
                injectM(MotionEvent.ACTION_SCROLL, t, 0, vs, hs)
            }
            else -> {
                releaseStuckInputs(force = true)
                val r1 = injectM(MotionEvent.ACTION_DOWN, t, MotionEvent.BUTTON_PRIMARY)
                if (!r1.first) {
                    // Fallback to touchscreen click tagged with Display ID if mouse click rejected
                    val t1 = buildMotion(t, t, MotionEvent.ACTION_DOWN, x, y, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0)
                    val ok1 = try { injectEvent(t1, did) } finally { t1.recycle() }
                    if (!ok1.first) return r1
                    var ok2: Pair<Boolean, String> = true to ""
                    try {
                        try { Thread.sleep(25) } catch (_: InterruptedException) {}
                    } finally {
                        val t2 = buildMotion(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0)
                        ok2 = try { injectEvent(t2, did) } finally { t2.recycle() }
                    }
                    return ok2
                }
                var r2: Pair<Boolean, String> = true to ""
                try {
                    try { Thread.sleep(25) } catch (_: InterruptedException) {}
                } finally {
                    r2 = injectM(MotionEvent.ACTION_UP, t, 0)
                    injectM(MotionEvent.ACTION_HOVER_MOVE, SystemClock.uptimeMillis(), 0)
                }
                r2
            }
        }
    }

    private fun handleKey(d: JSONObject): Pair<Boolean, String> {
        val did = d.optInt("display", 0)
        val code = d.optInt("code", 0)
        if (code <= 0) return false to "bad_keycode"
        val meta = d.optInt("meta", 0)
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD)
        val r1 = injectEvent(down, did)
        if (!r1.first) return r1
        val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
        return injectEvent(up, did)
    }

    // ------------------------------------------------------------------ SurfaceControl capture
    private fun ensureCapThread(): Handler {
        val h = capHandler
        if (h != null) return h
        val ht = HandlerThread("root-cap")
        ht.start()
        val nh = Handler(ht.looper)
        capThread = ht
        capHandler = nh
        return nh
    }

    private fun stopCap() {
        val r = capReader
        val tok = capToken
        capReader = null
        capToken = null
        try {
            if (tok != null) {
                scOpenTx?.invoke(null)
                scSetSurface?.invoke(null, tok, null)
                scDestroyDisplay?.invoke(null, tok)
                scCloseTx?.invoke(null)
            }
        } catch (_: Throwable) {
        }
        try { r?.close() } catch (_: Throwable) {}
    }

    private fun startCap(displayId: Int, fallbackW: Int, fallbackH: Int, fallbackLs: Int, maxW: Int, fps: Int, q: Int) {
        val h = ensureCapThread()
        h.post {
            stopCap()
            if (scCreateDisplay == null || scSetLayerStack == null || scSetSurface == null) {
                emit(JSONObject().put("type", "cap_err").put("err", "SurfaceControl APIs unavailable"))
                return@post
            }
            try {
                var rw = fallbackW.coerceAtLeast(320)
                var rh = fallbackH.coerceAtLeast(240)
                var ls = fallbackLs
                val dmg = dmgInst
                val gm = getDisplayInfoMethod
                if (dmg != null && gm != null) {
                    val di = gm.invoke(dmg, displayId)
                    if (di != null) {
                        val cls = di.javaClass
                        rw = cls.getField("logicalWidth").getInt(di).coerceAtLeast(320)
                        rh = cls.getField("logicalHeight").getInt(di).coerceAtLeast(240)
                        ls = cls.getField("layerStack").getInt(di)
                    }
                }
                capDisplayId = displayId
                capRealW = rw
                capRealH = rh
                capMaxW = maxW.coerceIn(320, 1920)
                capFps = fps.coerceIn(5, 30)
                capQ = q.coerceIn(20, 90)

                var cw = minOf(capMaxW, rw)
                cw -= cw % 2
                var ch = (rh.toLong() * cw / rw).toInt()
                ch -= ch % 2
                if (cw < 2 || ch < 2) return@post

                val tok = scCreateDisplay!!.invoke(null, "LocalDropCap", false) as IBinder
                val reader = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
                reader.setOnImageAvailableListener({ ir -> onCapImage(ir, cw, ch) }, h)

                scOpenTx!!.invoke(null)
                try {
                    scSetSurface!!.invoke(null, tok, reader.surface)
                    scSetProjection!!.invoke(null, tok, 0, Rect(0, 0, rw, rh), Rect(0, 0, cw, ch))
                    scSetLayerStack!!.invoke(null, tok, ls)
                } finally {
                    scCloseTx!!.invoke(null)
                }
                capToken = tok
                capReader = reader
                emit(JSONObject().put("type", "cap_ok").put("display", displayId).put("layerStack", ls).put("rw", rw).put("rh", rh).put("cw", cw).put("ch", ch))
            } catch (t: Throwable) {
                stopCap()
                emit(JSONObject().put("type", "cap_err").put("err", (t.cause ?: t).toString()))
            }
        }
    }

    private fun onCapImage(ir: ImageReader, cw: Int, ch: Int) {
        if (ir !== capReader) return
        val img = try { ir.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        try {
            val nowNs = System.nanoTime()
            val minGap = 1_000_000_000L / capFps.coerceAtLeast(5)
            if (nowNs - lastFrameNs < minGap) return
            lastFrameNs = nowNs

            val out = capClientOut ?: return
            val pl = img.planes[0]
            val ps = pl.pixelStride
            val rs = pl.rowStride
            val w = img.width
            val h = img.height
            val bw = w + (rs - ps * w) / ps
            val b = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888)
            b.copyPixelsFromBuffer(pl.buffer)
            val fin = if (bw != w) Bitmap.createBitmap(b, 0, 0, w, h) else b
            val bos = ByteArrayOutputStream(64 * 1024)
            fin.compress(Bitmap.CompressFormat.JPEG, capQ, bos)
            if (fin !== b) fin.recycle()
            b.recycle()
            val jpg = bos.toByteArray()

            synchronized(out) {
                out.writeInt(jpg.size)
                out.writeInt(capRealW)
                out.writeInt(capRealH)
                out.writeInt(cw)
                out.writeInt(ch)
                out.writeInt(capDisplayId)
                out.write(jpg)
                out.flush()
            }
        } catch (_: Throwable) {
            try { capClientOut?.close() } catch (_: Throwable) {}
            capClientOut = null
        } finally {
            img.close()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        var connectPort = 0
        var connectToken = ""
        for (a in args) {
            when {
                a.startsWith("--connect=") -> connectPort = a.substring(10).toIntOrNull() ?: 0
                a.startsWith("--token=") -> connectToken = a.substring(8)
            }
        }
        var cmdReader: BufferedReader? = null
        if (connectPort in 1..65535) {
            try {
                val s = Socket(InetAddress.getByName("127.0.0.1"), connectPort)
                s.tcpNoDelay = true
                ctrlSock = s
                val bw = java.io.BufferedWriter(java.io.OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                ctrlWriter = bw
                if (connectToken.isNotEmpty()) {
                    emit(JSONObject().put("type", "auth").put("token", connectToken))
                }
                cmdReader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            } catch (t: Throwable) {
                System.err.println("ctrl connect failed: $t")
                System.exit(1)
                return
            }
        }
        val (ok, refErr) = initReflection()
        val capPort = startCapSocket()
        emit(JSONObject()
            .put("type", "ready")
            .put("uid", Process.myUid())
            .put("backend", if (Process.myUid() == 0) "root" else "adb_shell")
            .put("ready", ok)
            .put("setDisplayId", setDisplayIdMethod != null)
            .put("surfaceControl", scCreateDisplay != null && scSetLayerStack != null)
            .put("capPort", capPort)
            .put("err", refErr))

        thread(isDaemon = true, name = "root-pointer-wd") {
            while (true) {
                try {
                    Thread.sleep(500)
                    releaseStuckInputs(force = false)
                } catch (_: Throwable) {
                }
            }
        }

        thread(isDaemon = true, name = "root-stdin") {
            try {
                val br = cmdReader ?: BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val d = JSONObject(line)
                        val id = d.optLong("id", 0)
                        when (d.optString("cmd")) {
                            "ping" -> emit(JSONObject().put("id", id).put("ok", true))
                            "cancel" -> {
                                releaseStuckInputs(force = true)
                                if (id > 0) emit(JSONObject().put("id", id).put("ok", true))
                            }
                            "touch" -> {
                                val t0 = System.nanoTime()
                                val (res, e) = handleTouch(d)
                                val us = (System.nanoTime() - t0) / 1000L
                                if (!res || id > 0) emit(JSONObject()
                                    .put("type", "inj_ack")
                                    .put("id", id)
                                    .put("ok", res)
                                    .put("err", e)
                                    .put("cmd", "touch")
                                    .put("sub", d.optString("phase", "tap"))
                                    .put("did", d.optInt("display", 0))
                                    .put("x", d.optDouble("x", 0.0).toInt())
                                    .put("y", d.optDouble("y", 0.0).toInt())
                                    .put("us", us))
                            }
                            "mouse" -> {
                                val t0 = System.nanoTime()
                                val (res, e) = handleMouse(d)
                                val us = (System.nanoTime() - t0) / 1000L
                                if (!res || id > 0) emit(JSONObject()
                                    .put("type", "inj_ack")
                                    .put("id", id)
                                    .put("ok", res)
                                    .put("err", e)
                                    .put("cmd", "mouse")
                                    .put("sub", d.optString("type", "hover"))
                                    .put("did", d.optInt("display", 0))
                                    .put("x", d.optDouble("x", 0.0).toInt())
                                    .put("y", d.optDouble("y", 0.0).toInt())
                                    .put("us", us))
                            }
                            "key" -> {
                                val t0 = System.nanoTime()
                                val (res, e) = handleKey(d)
                                val us = (System.nanoTime() - t0) / 1000L
                                if (!res || id > 0) emit(JSONObject()
                                    .put("type", "inj_ack")
                                    .put("id", id)
                                    .put("ok", res)
                                    .put("err", e)
                                    .put("cmd", "key")
                                    .put("sub", d.optInt("code", 0).toString())
                                    .put("did", d.optInt("display", 0))
                                    .put("us", us))
                            }
                            "cap_start" -> {
                                startCap(
                                    d.optInt("display", 0),
                                    d.optInt("rw", 1080),
                                    d.optInt("rh", 1920),
                                    d.optInt("ls", 0),
                                    d.optInt("w", 1280),
                                    d.optInt("fps", 25),
                                    d.optInt("q", 68),
                                )
                            }
                            "cap_stop" -> ensureCapThread().post { stopCap() }
                            "quit" -> {
                                releaseStuckInputs(force = true)
                                stopCap()
                                System.exit(0)
                            }
                        }
                    } catch (t: Throwable) {
                        emit(JSONObject().put("type", "cmd_err").put("err", t.toString()))
                    }
                }
            } catch (_: Throwable) {
            } finally {
                releaseStuckInputs(force = true)
                System.exit(0)
            }
        }
        Looper.loop()
    }
}
