package com.localdrop.tv

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Dual-Display Input Engine (Phone Display 0 + DeX Display 1+).
 * Routes Touch & Mouse inputs to the active DisplayController.state.displayId via:
 *   1) RootBridge (uid=0 app_process -> InputManager.injectInputEvent + reflected InputEvent.setDisplayId)
 *   2) AccessibilityService (InputService) fallback on Display 0 (or API 30+ setDisplayId)
 * Never uses shell `input tap`.
 */
object Input {
    @Volatile var cx = 0.5f
        private set
    @Volatile var cy = 0.5f
        private set
    @Volatile var cursorX = 540f
        private set
    @Volatile var cursorY = 960f
        private set
    @Volatile var curVer = 1
        private set
    @Volatile var received = 0
        private set
    @Volatile var lastInjectionBackend = "none"
        private set
    @Volatile var lastInjectionError = ""
        private set

    private var appCtx: Context? = null
    private val exec = Executors.newSingleThreadScheduledExecutor()

    @Volatile var onError: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        HostCursorOverlay.init(ctx)
        RootBridge.init(ctx)
        RootBridge.onInjectionError = { err ->
            recordError(err)
        }
        val st = DisplayController.state
        cursorX = (cx * st.width).coerceIn(0f, (st.width - 1).coerceAtLeast(0).toFloat())
        cursorY = (cy * st.height).coerceIn(0f, (st.height - 1).coerceAtLeast(0).toFloat())
    }

    val available: Boolean get() = RootBridge.alive || InputService.inst != null

    fun pingExecutor(onDone: () -> Unit) {
        try {
            exec.execute { onDone() }
        } catch (_: Exception) {
        }
    }

    fun activeState(): DisplayController.State = DisplayController.state

    fun onDisplayChanged(st: DisplayController.State) {
        exec.execute {
            releaseAllInternal()
            cursorX = (cx * (st.width - 1).coerceAtLeast(1)).coerceIn(0f, (st.width - 1).coerceAtLeast(0).toFloat())
            cursorY = (cy * (st.height - 1).coerceAtLeast(1)).coerceIn(0f, (st.height - 1).coerceAtLeast(0).toFloat())
            HostCursorOverlay.hide()
        }
    }

    fun releaseAll() {
        exec.execute { releaseAllInternal() }
    }

    private fun releaseAllInternal() {
        val hadActive = dragging || fingers.isNotEmpty() || rootTouchId != null
        dragJob?.cancel(false)
        dragJob = null
        dragging = false
        dragLive = false
        dragPts.clear()
        touchJob?.cancel(false)
        touchJob = null
        fingers.clear()
        liveId = null
        multi = false
        rootTouchId = null
        svc()?.abortActiveGestures()
        if (RootBridge.alive) RootBridge.cancelAll()
        if (hadActive) BlackBox.record("W", "INPUT", "releaseAll forced pointer release")
    }

    private fun svc(): InputService? = InputService.inst
    private fun now(): Long = SystemClock.uptimeMillis()

    private var activeTid = 0L

    private fun recordError(msg: String) {
        lastInjectionError = msg
        InputService.lastError = msg
        Cfg.lastError = msg
        val st = activeState()
        BlackBox.record("W", "INPUT", msg, "display" to st.displayId, "backend" to lastInjectionBackend)
        if (activeTid > 0L) BlackBox.finishTrace(activeTid, "failed", msg, lastInjectionBackend)
        onError?.invoke(msg)
    }

    private fun clearError() {
        if (lastInjectionError.isNotEmpty()) lastInjectionError = ""
    }

    fun handle(d: JSONObject, tid: Long = 0L) {
        received++
        exec.execute {
            activeTid = tid
            try {
                dispatch(d)
            } catch (e: Exception) {
                recordError(e.toString())
            } finally {
                activeTid = 0L
            }
        }
    }

    fun moveRel(dx: Double, dy: Double, tid: Long = 0L) {
        received++
        BlackBox.bump("input.mouse_move")
        exec.execute {
            activeTid = tid
            try {
                doMove(dx, dy)
            } finally {
                activeTid = 0L
            }
        }
    }

    private fun shouldUseRootForDisplay(did: Int): Boolean {
        if (!RootBridge.alive) return false
        if (did != Display.DEFAULT_DISPLAY) return RootBridge.supportsDisplayId
        // On Phone Display 0: prefer battle-tested AccessibilityService if available; use Root/ADB companion as fallback
        return InputService.inst == null
    }

    /** Injects via RootBridge (non-blocking — never forks su on input thread). */
    private fun rootInjectMouse(type: String, x: Float, y: Float, did: Int, vs: Float = 0f, hs: Float = 0f, tid: Long = 0L): Boolean {
        if (!shouldUseRootForDisplay(did)) return false
        if (RootBridge.sendMouse(type, x, y, did, vs, hs, tid)) {
            lastInjectionBackend = "root_input_manager(d=$did)"
            clearError()
            return true
        }
        return false
    }

    private fun rootInjectTouch(phase: String, x: Float, y: Float, did: Int, tid: Long = 0L): Boolean {
        if (!shouldUseRootForDisplay(did)) return false
        if (RootBridge.sendTouch(phase, x, y, did, tid)) {
            lastInjectionBackend = "root_input_manager(d=$did)"
            clearError()
            return true
        }
        return false
    }

    private fun updateNormalizedCursor(px: Float, py: Float, st: DisplayController.State) {
        val mw = (st.width - 1).coerceAtLeast(1).toFloat()
        val mh = (st.height - 1).coerceAtLeast(1).toFloat()
        cursorX = px.coerceIn(0f, mw)
        cursorY = py.coerceIn(0f, mh)
        val nx = (cursorX / mw).coerceIn(0f, 1f)
        val ny = (cursorY / mh).coerceIn(0f, 1f)
        if (nx != cx || ny != cy) {
            cx = nx
            cy = ny
            curVer++
        }
    }

    private fun setCursor(nx: Float, ny: Float) {
        val st = activeState()
        val px = nx.coerceIn(0f, 1f) * (st.width - 1).coerceAtLeast(1)
        val py = ny.coerceIn(0f, 1f) * (st.height - 1).coerceAtLeast(1)
        updateNormalizedCursor(px, py, st)
        val tid = activeTid
        val passTid = if (Cfg.deepTrace) tid else 0L
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val xyLbl = "(${cursorX.toInt()},${cursorY.toInt()})"
        if (dragging) {
            if (rootInjectMouse("move", cursorX, cursorY, st.displayId, 0f, 0f, passTid)) {
                BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", if (passTid > 0L) "dispatched" else "ok", if (passTid == 0L) "Root hover drag" else "")
                HostCursorOverlay.show(st.displayId, cursorX, cursorY, true)
                return
            }
            val p = floatArrayOf(cursorX, cursorY)
            if (dragLive) svc()?.liveAdd(p) else dragPts.add(p)
            BlackBox.finishTrace(tid, "ok", "Accessibility abs drag queued", "accessibility(D${st.displayId})")
        } else if (!Cfg.dexPadMode) {
            if (rootInjectMouse("hover", cursorX, cursorY, st.displayId, 0f, 0f, passTid)) {
                BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", if (passTid > 0L) "dispatched" else "ok", if (passTid == 0L) "Root HOVER_MOVE" else "")
                HostCursorOverlay.show(st.displayId, cursorX, cursorY, false)
                return
            }
            if (st.displayId == Display.DEFAULT_DISPLAY || Build.VERSION.SDK_INT >= 30) {
                HostCursorOverlay.show(st.displayId, cursorX, cursorY, false)
                BlackBox.finishTrace(tid, "ok", "Software cursor overlay updated (no mouse hover injection)", "cursor_overlay(D${st.displayId})")
            } else {
                BlackBox.finishTrace(tid, "dropped", "DeX D${st.displayId} hover skipped (no Root setDisplayId)", "none")
            }
        }
    }

    private fun dexPadActiveNow(st: DisplayController.State): Boolean =
        Cfg.dexPadMode && st.displayId != Display.DEFAULT_DISPLAY

    private fun doMove(dx: Double, dy: Double) {
        if (!dx.isFinite() || !dy.isFinite()) return
        val tid = activeTid
        val st = activeState()
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        if (dexPadActiveNow(st)) {
            val s = svc()
            if (s == null) {
                BlackBox.updateTraceRouting(tid, dispLbl, "dxy(${dx.toInt()},${dy.toInt()})", "dex_pad", "dropped", "DeX Touchpad ON but AccessibilityService is OFF")
                return
            }
            s.padMove(dx.toFloat(), dy.toFloat())
            lastInjectionBackend = "dex_pad"
            BlackBox.updateTraceRouting(tid, dispLbl, "dxy(${dx.toInt()},${dy.toInt()})", "dex_pad", "ok", "Relayed via DeX Touchpad on D0")
            return
        }
        val nextX = (cursorX + dx.toFloat()).coerceIn(0f, (st.width - 1).coerceAtLeast(0).toFloat())
        val nextY = (cursorY + dy.toFloat()).coerceIn(0f, (st.height - 1).coerceAtLeast(0).toFloat())
        updateNormalizedCursor(nextX, nextY, st)
        val xyLbl = "(${cursorX.toInt()},${cursorY.toInt()})"
        val passTid = if (Cfg.deepTrace) tid else 0L

        if (dragging) {
            if (rootInjectMouse("move", cursorX, cursorY, st.displayId, 0f, 0f, passTid)) {
                BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", if (passTid > 0L) "dispatched" else "ok", if (passTid == 0L) "Root MOVE drag" else "")
                HostCursorOverlay.show(st.displayId, cursorX, cursorY, true)
                return
            }
            val p = floatArrayOf(cursorX, cursorY)
            if (dragLive) svc()?.liveAdd(p) else dragPts.add(p)
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "accessibility(D${st.displayId})", "ok", "Buffered/Live accessibility drag point")
            return
        }

        if (rootInjectMouse("hover", cursorX, cursorY, st.displayId, 0f, 0f, passTid)) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", if (passTid > 0L) "dispatched" else "ok", if (passTid == 0L) "Root HOVER_MOVE" else "")
            HostCursorOverlay.show(st.displayId, cursorX, cursorY, false)
            return
        }
        HostCursorOverlay.show(st.displayId, cursorX, cursorY, false)
        if (st.displayId != Display.DEFAULT_DISPLAY && !RootBridge.alive) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "cursor_only", "dropped", "DeX D${st.displayId} pointer move has no RootDaemon")
        } else {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "cursor_overlay(D0)", "ok", "Software cursor moved on Phone D0 (click uses Accessibility tap)")
        }
    }

    // ---------------------------------------------------------------- mouse buttons
    private var dragging = false
    private var dragLive = false
    private val dragPts = ArrayList<FloatArray>()
    private var dragT0 = 0L
    private var dragJob: ScheduledFuture<*>? = null

    private fun click(button: String, double: Boolean) {
        BlackBox.bump("input.mouse_click")
        val st = activeState()
        val tid = activeTid
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val xyLbl = "(${cursorX.toInt()},${cursorY.toInt()})"
        if (dexPadActiveNow(st)) {
            val s = svc()
            if (s == null) {
                BlackBox.finishTrace(tid, "dropped", "dex_pad requires AccessibilityService", "dex_pad")
                return
            }
            s.padClick(button)
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "dex_pad", "ok", "DeX Touchpad click($button) dispatched")
            BlackBox.finishTrace(tid, "ok", "DeX Touchpad click($button)", "dex_pad")
            return
        }
        HostCursorOverlay.show(st.displayId, cursorX, cursorY, true)

        if (button == "middle") {
            if (rootInjectKey(KeyEvent.KEYCODE_BACK, 0, st.displayId, tid)) {
                BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_key(D${st.displayId})", "dispatched")
                return
            }
            val s = svc()
            if (s == null) {
                BlackBox.finishTrace(tid, "dropped", "Middle click (BACK) dropped: no Root/Accessibility", "none")
                return
            }
            s.global(AccessibilityService.GLOBAL_ACTION_BACK, tid)
            return
        }

        val kind = when (button) {
            "right" -> "rclick"
            else -> "click"
        }
        if (rootInjectMouse(kind, cursorX, cursorY, st.displayId, 0f, 0f, tid)) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", "dispatched")
            if (double && kind == "click") {
                Thread.sleep(60)
                rootInjectMouse("click", cursorX, cursorY, st.displayId)
            }
            return
        }

        // Fallback via AccessibilityService (Display 0 or API 30+)
        val s = svc()
        if (s == null || (st.displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < 30)) {
            recordError("Cannot click Display ${st.displayId}: Root daemon failed (${RootBridge.lastError}) and Accessibility cannot target DeX on Android ${Build.VERSION.RELEASE}")
            return
        }
        lastInjectionBackend = "accessibility(d=${st.displayId})"
        BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "acc_gesture(D${st.displayId})", "dispatched")
        val p = floatArrayOf(cursorX, cursorY)
        when (button) {
            "right" -> s.gesture(listOf(InputService.Stroke(listOf(p), 0, 650)), tid)
            else -> if (double) {
                s.gesture(listOf(InputService.Stroke(listOf(p), 0, 40), InputService.Stroke(listOf(p), 120, 40)), tid)
            } else {
                s.gesture(listOf(InputService.Stroke(listOf(p), 0, 50)), tid)
            }
        }
    }

    private fun down() {
        val st = activeState()
        val tid = activeTid
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val xyLbl = "(${cursorX.toInt()},${cursorY.toInt()})"
        if (dexPadActiveNow(st)) {
            val s = svc()
            if (s == null) {
                recordError("DeX Touchpad Mode needs Accessibility Service ON (or switch OFF DeX Touchpad in Settings)")
                return
            }
            dragging = true
            dragJob?.cancel(false)
            dragJob = exec.schedule({ if (dragging) up() }, 2000, TimeUnit.MILLISECONDS)
            s.padDrag(true)
            BlackBox.finishTrace(tid, "ok", "DeX Touchpad drag down started", "dex_pad")
            return
        }
        dragging = true
        dragT0 = now()
        dragPts.clear()
        dragJob?.cancel(false)
        dragJob = exec.schedule({ if (dragging) up() }, 2200, TimeUnit.MILLISECONDS)
        if (rootInjectMouse("down", cursorX, cursorY, st.displayId, 0f, 0f, tid)) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", "dispatched")
            HostCursorOverlay.show(st.displayId, cursorX, cursorY, true)
            return
        }
        val s = svc() ?: run {
            recordError("Drag down failed on Display ${st.displayId}: ${RootBridge.lastError}")
            return
        }
        val p = floatArrayOf(cursorX, cursorY)
        dragLive = s.liveUsable()
        if (dragLive) s.liveBegin(p) else dragPts.add(p)
        BlackBox.finishTrace(tid, "ok", "Accessibility mouse down (live=$dragLive)", "accessibility(D${st.displayId})")
    }

    private fun up() {
        dragJob?.cancel(false)
        dragJob = null
        val tid = activeTid
        if (!dragging) {
            BlackBox.finishTrace(tid, "dropped", "Ignored mouse up (not dragging)")
            return
        }
        dragging = false
        val st = activeState()
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val xyLbl = "(${cursorX.toInt()},${cursorY.toInt()})"
        if (dexPadActiveNow(st)) {
            svc()?.padDrag(false)
            BlackBox.finishTrace(tid, "ok", "DeX Touchpad drag up released", "dex_pad")
            return
        }
        if (rootInjectMouse("up", cursorX, cursorY, st.displayId, 0f, 0f, tid)) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", "dispatched")
            HostCursorOverlay.show(st.displayId, cursorX, cursorY, false)
            return
        }
        val s = svc() ?: run {
            BlackBox.finishTrace(tid, "dropped", "Mouse up dropped (no Root/Accessibility)", "none")
            return
        }
        if (dragLive) {
            s.liveEnd(floatArrayOf(cursorX, cursorY))
            BlackBox.finishTrace(tid, "ok", "Accessibility live drag ended", "acc_live(D${st.displayId})")
            return
        }
        val pts = ArrayList(dragPts)
        dragPts.clear()
        if (pts.isEmpty()) {
            BlackBox.finishTrace(tid, "dropped", "Empty drag points buffer", "accessibility")
            return
        }
        val held = now() - dragT0
        val first = pts[0]
        val last = pts[pts.size - 1]
        val moved = Math.hypot((last[0] - first[0]).toDouble(), (last[1] - first[1]).toDouble())
        if (moved < 8) {
            s.gesture(listOf(InputService.Stroke(listOf(first), 0, if (held > 450) held.coerceAtMost(3000) else 50)), tid)
            return
        }
        s.gesture(listOf(InputService.Stroke(thin(pts, 80), 0, held.coerceIn(120, 10_000))), tid)
    }

    private fun thin(pts: List<FloatArray>, max: Int): List<FloatArray> {
        if (pts.size <= max) return pts
        val out = ArrayList<FloatArray>(max)
        val step = (pts.size - 1).toDouble() / (max - 1)
        for (i in 0 until max) out.add(pts[Math.round(i * step).toInt().coerceAtMost(pts.size - 1)])
        return out
    }

    // ---------------------------------------------------------------- wheel
    private var scrollY = 0.0
    private var scrollX = 0.0
    private var zoomAcc = 0.0
    private var scrollJob: ScheduledFuture<*>? = null
    private var pendingScrollTid = 0L

    private fun scroll(dy: Double, dx: Double, ctrl: Boolean) {
        if (activeTid > 0L) pendingScrollTid = activeTid
        if (ctrl) zoomAcc += dy else {
            scrollY += dy
            scrollX += dx
        }
        if (scrollJob == null) scrollJob = exec.schedule({ flushScroll() }, 80, TimeUnit.MILLISECONDS)
    }

    private fun flushScroll() {
        scrollJob = null
        val tid = pendingScrollTid
        pendingScrollTid = 0L
        val st = activeState()
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val w = st.width.toFloat()
        val h = st.height.toFloat()
        if (zoomAcc != 0.0) {
            val s = svc()
            val d = (zoomAcc / 120.0 * 0.08 * minOf(w, h)).toFloat().coerceIn(-0.35f * w, 0.35f * w)
            zoomAcc = 0.0
            if (s == null) {
                BlackBox.finishTrace(tid, "dropped", "Zoom pinch requires AccessibilityService", "none")
                return
            }
            val gap0 = if (d > 0) 0.05f * w else 0.05f * w - d
            val gap1 = (gap0 + d).coerceAtLeast(0.02f * w)
            BlackBox.updateTraceRouting(tid, dispLbl, "zoom", "acc_gesture(D${st.displayId})", "dispatched")
            s.gesture(listOf(
                InputService.Stroke(listOf(floatArrayOf(cursorX - gap0, cursorY), floatArrayOf(cursorX - gap1, cursorY)), 0, 280),
                InputService.Stroke(listOf(floatArrayOf(cursorX + gap0, cursorY), floatArrayOf(cursorX + gap1, cursorY)), 0, 280),
            ), tid)
            return
        }
        val vs = (scrollY / 120.0).toFloat().coerceIn(-8f, 8f)
        val hs = (-scrollX / 120.0).toFloat().coerceIn(-8f, 8f)
        scrollY = 0.0
        scrollX = 0.0
        if (Math.abs(vs) < 0.05f && Math.abs(hs) < 0.05f) {
            BlackBox.finishTrace(tid, "dropped", "Scroll delta below threshold")
            return
        }

        if (dexPadActiveNow(st)) {
            val s = svc()
            if (s == null) {
                BlackBox.finishTrace(tid, "dropped", "DeX Pad scroll needs AccessibilityService ON", "dex_pad")
                return
            }
            s.padScroll((vs * 0.12f * h), (hs * 0.12f * w))
            BlackBox.finishTrace(tid, "ok", "DeX Touchpad 2-finger scroll", "dex_pad")
            return
        }
        if (rootInjectMouse("scroll", cursorX, cursorY, st.displayId, vs, hs, if (Cfg.deepTrace) tid else 0L)) {
            if (!Cfg.deepTrace) BlackBox.finishTrace(tid, "ok", "Root scroll (v=$vs, h=$hs)", "root_im(D${st.displayId})")
            return
        }

        val s = svc() ?: run {
            BlackBox.finishTrace(tid, "dropped", "Scroll requires Root (uid=0) or Accessibility", "none")
            return
        }
        val ddy = (vs * 0.12f * h).coerceIn(-0.7f * h, 0.7f * h)
        val ddx = (hs * 0.12f * w).coerceIn(-0.7f * w, 0.7f * w)
        var x0 = cursorX
        var y0 = cursorY
        if (y0 + ddy > h - 2) y0 = h - 2 - ddy
        if (y0 + ddy < 1) y0 = 1 - ddy
        if (x0 + ddx > w - 2) x0 = w - 2 - ddx
        if (x0 + ddx < 1) x0 = 1 - ddx
        BlackBox.updateTraceRouting(tid, dispLbl, "scroll(${ddx.toInt()},${ddy.toInt()})", "acc_gesture(D${st.displayId})", "dispatched")
        s.gesture(listOf(InputService.Stroke(listOf(floatArrayOf(x0, y0), floatArrayOf(x0 + ddx, y0 + ddy)), 0, 260)), tid)
    }

    // ---------------------------------------------------------------- touch (explicit X,Y + multi-touch pts)
    private fun handleDirectTouch(d: JSONObject) {
        BlackBox.bump("input.touch")
        val tid = activeTid
        val st = activeState()
        val hasNorm = d.has("nx") && d.has("ny")
        val target: FloatArray = if (hasNorm) {
            floatArrayOf(
                (d.optDouble("nx", 0.5).coerceIn(0.0, 1.0) * (st.width - 1)).toFloat(),
                (d.optDouble("ny", 0.5).coerceIn(0.0, 1.0) * (st.height - 1)).toFloat(),
            )
        } else {
            val cw = d.optDouble("ctrl_w", d.optDouble("width", st.width.toDouble()))
            val ch = d.optDouble("ctrl_h", d.optDouble("height", st.height.toDouble()))
            DisplayController.mapCoordinates(d.optDouble("x", 0.0), d.optDouble("y", 0.0), cw, ch)
        }
        val phase = d.optString("phase", "tap")
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        val xyLbl = "(${target[0].toInt()},${target[1].toInt()})"
        updateNormalizedCursor(target[0], target[1], st)
        HostCursorOverlay.hide()

        if (rootInjectTouch(phase, target[0], target[1], st.displayId, tid)) {
            BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "root_im(D${st.displayId})", "dispatched")
            return
        }

        if (st.displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < 30) {
            recordError("Touch on DeX Display ${st.displayId} failed: ${RootBridge.lastError}")
            return
        }
        val s = svc() ?: run {
            recordError("Touch failed on D${st.displayId}: AccessibilityService & Root unavailable")
            return
        }
        lastInjectionBackend = "accessibility(d=${st.displayId})"
        BlackBox.updateTraceRouting(tid, dispLbl, xyLbl, "accessibility(D${st.displayId})", "dispatched")
        when (phase) {
            "down" -> if (s.liveUsable()) {
                s.liveBegin(target)
                BlackBox.finishTrace(tid, "ok", "Accessibility Live down", "acc_live(D${st.displayId})")
            } else s.gesture(listOf(InputService.Stroke(listOf(target), 0, 50)), tid)
            "move" -> {
                if (s.liveUsable()) s.liveAdd(target)
                BlackBox.finishTrace(tid, "ok", "Accessibility Live move", "acc_live(D${st.displayId})")
            }
            "up" -> {
                if (s.liveUsable()) s.liveEnd(target)
                BlackBox.finishTrace(tid, "ok", "Accessibility Live up", "acc_live(D${st.displayId})")
            }
            "long" -> s.gesture(listOf(InputService.Stroke(listOf(target), 0, 650)), tid)
            else -> s.gesture(listOf(InputService.Stroke(listOf(target), 0, 50)), tid)
        }
    }

    private class Finger {
        val pts = ArrayList<FloatArray>()
        val ts = ArrayList<Long>()
        var up = false
    }

    private val fingers = LinkedHashMap<String, Finger>()
    private var touchT0 = 0L
    private var touchLast = 0L
    private var touchJob: ScheduledFuture<*>? = null
    private var liveId: String? = null
    private var multi = false
    private var rootTouchId: String? = null

    private fun touch(pts: JSONArray) {
        val tid = activeTid
        val stState = activeState()
        val dispLbl = "${stState.mode}:D${stState.displayId}(${stState.width}x${stState.height})"
        val t = now()
        if (fingers.isEmpty()) HostCursorOverlay.hide()

        // Use Root touch ONLY for DeX Display 1+ (or Display 0 when AccessibilityService isn't active)
        if (shouldUseRootForDisplay(stState.displayId) && pts.length() >= 1) {
            val p0 = pts.optJSONObject(0)
            if (p0 != null) {
                val id = p0.optString("id", "0")
                val st = p0.optString("s", "m")
                val x = p0.optDouble("x", Double.NaN)
                val y = p0.optDouble("y", Double.NaN)
                if (x.isFinite() && y.isFinite()) {
                    val tx = (x.coerceIn(0.0, 1.0) * (stState.width - 1)).toFloat()
                    val ty = (y.coerceIn(0.0, 1.0) * (stState.height - 1)).toFloat()
                    updateNormalizedCursor(tx, ty, stState)
                    val phase = when {
                        st == "u" -> "up".also { rootTouchId = null }
                        rootTouchId == null || st == "d" -> "down".also { rootTouchId = id }
                        else -> "move"
                    }
                    val passTid = if (Cfg.deepTrace || phase != "move") tid else 0L
                    if (rootInjectTouch(phase, tx, ty, stState.displayId, passTid)) {
                        BlackBox.updateTraceRouting(tid, dispLbl, "(${tx.toInt()},${ty.toInt()})", "root_im(D${stState.displayId})", if (passTid > 0L) "dispatched" else "ok", if (passTid == 0L) "Root touch $phase" else "")
                        return
                    }
                }
            }
        }

        if (stState.displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < 30) {
            recordError("Touch on Display ${stState.displayId} requires Root (uid=0): ${RootBridge.lastError}")
            return
        }
        val s = svc() ?: run {
            recordError("Touch on Display ${stState.displayId} requires Root (uid=0) or Accessibility on Phone")
            return
        }
        lastInjectionBackend = "accessibility(d=${stState.displayId})"
        for (i in 0 until minOf(pts.length(), 10)) {
            val p = pts.optJSONObject(i) ?: continue
            val id = p.optString("id", "0")
            val st = p.optString("s", "m")
            val x = p.optDouble("x", Double.NaN)
            val y = p.optDouble("y", Double.NaN)
            if (!x.isFinite() || !y.isFinite()) continue
            val px = floatArrayOf((x.coerceIn(0.0, 1.0) * (stState.width - 1)).toFloat(), (y.coerceIn(0.0, 1.0) * (stState.height - 1)).toFloat())
            var f = fingers[id]
            if (f == null || f.up) {
                if (st == "u") continue
                if (fingers.isEmpty() || fingers.values.all { it.up }) {
                    fingers.clear()
                    touchT0 = t
                    multi = false
                    liveId = null
                    if (s.liveUsable()) {
                        liveId = id
                        s.liveBegin(px)
                    }
                } else if (!multi) {
                    multi = true
                    if (liveId != null) {
                        val lf = fingers[liveId!!]
                        s.liveEnd(lf?.pts?.lastOrNull())
                    }
                }
                f = Finger()
                fingers[id] = f
            } else if (!multi && id == liveId) {
                s.liveAdd(px)
            }
            f.pts.add(px)
            f.ts.add(t)
            if (st == "u") {
                f.up = true
                if (!multi && id == liveId) s.liveEnd(px)
            }
        }
        touchLast = t
        if (fingers.isNotEmpty() && fingers.values.all { it.up }) {
            finishTouch(tid)
        } else {
            if (touchJob == null && fingers.isNotEmpty()) {
                touchJob = exec.schedule({ touchWatchdog() }, 1500, TimeUnit.MILLISECONDS)
            }
            BlackBox.finishTrace(tid, "ok", "Accessibility touch stroke updated", "accessibility(D${stState.displayId})")
        }
    }

    private fun touchWatchdog() {
        touchJob = null
        if (fingers.isEmpty()) return
        if (now() - touchLast >= 1400) {
            for (f in fingers.values) f.up = true
            if (!multi && liveId != null) svc()?.liveEnd(null)
            finishTouch()
        } else {
            touchJob = exec.schedule({ touchWatchdog() }, 1500, TimeUnit.MILLISECONDS)
        }
    }

    private fun finishTouch(tid: Long = 0L) {
        touchJob?.cancel(false)
        touchJob = null
        val wasLive = liveId != null && !multi
        val list = ArrayList<InputService.Stroke>()
        if (!wasLive) {
            for (f in fingers.values) {
                if (f.pts.isEmpty()) continue
                val start = f.ts[0] - touchT0
                var dur = f.ts[f.ts.size - 1] - f.ts[0]
                val first = f.pts[0]
                val last = f.pts[f.pts.size - 1]
                val moved = Math.hypot((last[0] - first[0]).toDouble(), (last[1] - first[1]).toDouble())
                if (moved < 10) {
                    if (dur < 60) dur = 60
                    list.add(InputService.Stroke(listOf(first), start, dur))
                } else {
                    list.add(InputService.Stroke(thin(f.pts, 80), start, dur.coerceAtLeast(60)))
                }
            }
        }
        val lastPt = fingers.values.firstOrNull()?.pts?.lastOrNull()
        fingers.clear()
        liveId = null
        multi = false
        if (lastPt != null) updateNormalizedCursor(lastPt[0], lastPt[1], activeState())
        if (list.isNotEmpty()) svc()?.gesture(list, tid)
        else BlackBox.finishTrace(tid, "ok", "Accessibility live touch finished", "acc_live(D${activeState().displayId})")
    }

    // ---------------------------------------------------------------- global actions & keys
    private fun rootInjectKey(code: Int, meta: Int, did: Int, tid: Long = 0L): Boolean {
        return RootBridge.alive && RootBridge.sendKey(code, meta, did, tid)
    }

    fun globalByName(what: String): Boolean {
        val did = activeState().displayId
        val tid = activeTid
        if (what == "back" && rootInjectKey(KeyEvent.KEYCODE_BACK, 0, did, tid)) return true
        if (what == "home" && rootInjectKey(KeyEvent.KEYCODE_HOME, 0, did, tid)) return true
        if (what == "recents" && rootInjectKey(KeyEvent.KEYCODE_APP_SWITCH, 0, did, tid)) return true
        val s = svc() ?: run {
            recordError("Global action '$what' requires Root (uid=0) or Accessibility on Phone")
            return false
        }
        val a = when (what) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "split" -> AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "lock" -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else return false
            "screenshot" -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            else -> return false
        }
        s.global(a, tid)
        return true
    }

    // ---------------------------------------------------------------- volume / media / apps
    fun volumeInfo(ctx: Context): IntArray {
        return try {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val muted = if (Build.VERSION.SDK_INT >= 23 && am.isStreamMute(AudioManager.STREAM_MUSIC)) 1 else 0
            intArrayOf(cur, max, muted)
        } catch (_: Exception) {
            intArrayOf(0, 15, 0)
        }
    }

    fun volume(dir: String, level: Int = -1) {
        val c = appCtx ?: return
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when (dir) {
                "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "mute" -> if (Build.VERSION.SDK_INT >= 23) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                }
                "set" -> if (level >= 0) {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, level.coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
                }
            }
        } catch (e: Exception) {
            recordError(e.toString())
        }
    }

    fun media(cmd: String) {
        if (StudioStageActivity.handleMediaCommand(cmd)) return
        val code = when (cmd.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "playpause", "play_pause", "mediaplaypause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "medianext" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous", "mediaprev", "mediaprevious" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop", "mediastop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return
        }
        val c = appCtx ?: return
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (e: Exception) {
            recordError(e.toString())
        }
    }

    fun appsList(ctx: Context): JSONArray {
        val out = JSONArray()
        try {
            val pm = ctx.packageManager
            val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val list = pm.queryIntentActivities(q, 0)
            val seen = HashSet<String>()
            val items = ArrayList<Pair<String, String>>()
            for (ri in list) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!seen.add(pkg)) continue
                val label = try {
                    ri.loadLabel(pm)?.toString()?.trim()?.ifEmpty { pkg } ?: pkg
                } catch (_: Exception) {
                    pkg
                }
                items.add(label to pkg)
            }
            items.sortWith(compareByDescending<Pair<String, String>> { it.second == ctx.packageName }.thenBy { it.first.lowercase() })
            for ((label, pkg) in items) {
                out.put(JSONObject().put("name", label).put("pkg", pkg).put("self", pkg == ctx.packageName))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun launch(target0: String, displayPref: String = ""): Pair<Boolean, String> {
        val c = appCtx ?: return false to "not_ready"
        val target = target0.trim()
        if (target.isEmpty()) return false to "empty"
        val pm = c.packageManager
        var intent: Intent? = null
        if (target.contains("://")) {
            intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            intent = pm.getLaunchIntentForPackage(target)
            if (intent == null) {
                try {
                    val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    val list = pm.queryIntentActivities(q, 0)
                    val match = list.firstOrNull {
                        it.activityInfo?.packageName.equals(target, true) ||
                            it.loadLabel(pm).toString().equals(target, true)
                    } ?: list.firstOrNull {
                        it.loadLabel(pm).toString().contains(target, true) ||
                            (it.activityInfo?.packageName?.contains(target, true) == true)
                    }
                    if (match != null) {
                        intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
                    }
                } catch (_: Exception) {
                }
            }
        }
        if (intent == null) return false to "not_found"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val did = when (displayPref) {
            "phone" -> Display.DEFAULT_DISPLAY
            "dex" -> Util.externalDisplay(c)?.id ?: Display.DEFAULT_DISPLAY
            else -> activeState().displayId
        }
        return try {
            if (did != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= 26) {
                try {
                    val opts = ActivityOptions.makeBasic().setLaunchDisplayId(did).toBundle()
                    c.startActivity(intent, opts)
                    true to ""
                } catch (_: Exception) {
                    c.startActivity(intent)
                    true to ""
                }
            } else {
                c.startActivity(intent)
                true to ""
            }
        } catch (e: Exception) {
            false to (e.localizedMessage ?: "launch_failed")
        }
    }

    // ---------------------------------------------------------------- keys
    private fun mods(d: JSONObject): Set<String> {
        val a = d.optJSONArray("mods") ?: return emptySet()
        val out = HashSet<String>()
        for (i in 0 until a.length()) out.add(a.optString(i).lowercase())
        return out
    }

    private fun key(k0: String, mods: Set<String>, count: Int) {
        val tid = activeTid
        val k = k0.lowercase()
        when (k) {
            "volumeup", "volume_up" -> { repeat(count) { volume("up") }; BlackBox.finishTrace(tid, "ok", "Key volume up x$count", "audio_mgr"); return }
            "volumedown", "volume_down" -> { repeat(count) { volume("down") }; BlackBox.finishTrace(tid, "ok", "Key volume down x$count", "audio_mgr"); return }
            "volumemute", "volume_mute" -> { volume("mute"); BlackBox.finishTrace(tid, "ok", "Key volume mute", "audio_mgr"); return }
            "mediaplaypause", "playpause", "play_pause" -> { media("playpause"); BlackBox.finishTrace(tid, "ok", "Media playpause", "audio_mgr"); return }
            "medianext" -> { media("next"); BlackBox.finishTrace(tid, "ok", "Media next", "audio_mgr"); return }
            "mediaprev", "mediaprevious" -> { media("prev"); BlackBox.finishTrace(tid, "ok", "Media prev", "audio_mgr"); return }
            "mediastop" -> { media("stop"); BlackBox.finishTrace(tid, "ok", "Media stop", "audio_mgr"); return }
        }
        val did = activeState().displayId
        val ctrl = "ctrl" in mods || "control" in mods
        val alt = "alt" in mods
        val win = "win" in mods || "meta" in mods || "lwin" in mods

        // Direct KeyEvent injection for hardware keys when RootBridge is active on Display 1+
        val directCode = when (k) {
            "backspace", "back_space" -> KeyEvent.KEYCODE_DEL
            "delete", "del" -> KeyEvent.KEYCODE_FORWARD_DEL
            "enter", "return" -> KeyEvent.KEYCODE_ENTER
            "escape", "esc", "browserback", "back" -> KeyEvent.KEYCODE_BACK
            "lwin", "rwin", "win", "meta", "super", "os" -> KeyEvent.KEYCODE_HOME
            "home" -> KeyEvent.KEYCODE_MOVE_HOME
            "end" -> KeyEvent.KEYCODE_MOVE_END
            "left", "arrowleft" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right", "arrowright" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up", "arrowup" -> KeyEvent.KEYCODE_DPAD_UP
            "down", "arrowdown" -> KeyEvent.KEYCODE_DPAD_DOWN
            "tab" -> KeyEvent.KEYCODE_TAB
            "space" -> KeyEvent.KEYCODE_SPACE
            else -> 0
        }
        if (directCode != 0 && !ctrl && !alt && !win && rootInjectKey(directCode, 0, did, tid)) {
            repeat((count - 1).coerceAtLeast(0)) { rootInjectKey(directCode, 0, did) }
            return
        }

        val s = svc() ?: run {
            recordError("Key '$k0' on D$did requires Root (uid=0) or Accessibility on Phone")
            return
        }
        var scrollHandled = false
        repeat(count) {
            when {
                ctrl && k == "c" -> s.nodeAction(AccessibilityNodeInfo.ACTION_COPY)
                ctrl && k == "x" -> s.nodeAction(AccessibilityNodeInfo.ACTION_CUT)
                ctrl && k == "v" -> s.nodeAction(AccessibilityNodeInfo.ACTION_PASTE)
                ctrl && k == "a" -> s.selectAll()
                alt && k == "tab" -> globalByName("recents")
                alt && (k == "f4" || k == "left") -> globalByName("back")
                win && k == "d" -> globalByName("home")
                win && (k == "a" || k == "n") -> globalByName("notifications")
                win && k == "l" -> globalByName("lock")
                win && k == "tab" -> globalByName("recents")
                win && k == "s" -> globalByName("screenshot")
                k == "printscreen" || k == "prtsc" -> globalByName("screenshot")
                k == "backspace" || k == "back_space" -> s.backspace(false)
                k == "delete" || k == "del" -> s.backspace(true)
                k == "enter" || k == "return" -> s.enter()
                k == "escape" || k == "esc" || k == "browserback" || k == "back" -> globalByName("back")
                k == "lwin" || k == "rwin" || k == "win" || k == "meta" || k == "super" || k == "os" -> globalByName("home")
                k == "home" -> s.moveCaret(-1, true)
                k == "end" -> s.moveCaret(1, true)
                k == "left" || k == "arrowleft" -> s.moveCaret(-1)
                k == "right" || k == "arrowright" -> s.moveCaret(1)
                k == "up" || k == "arrowup" -> { scroll(120.0, 0.0, false); scrollHandled = true }
                k == "down" || k == "arrowdown" -> { scroll(-120.0, 0.0, false); scrollHandled = true }
                k == "pageup" || k == "pgup" || k == "prior" -> { scroll(600.0, 0.0, false); scrollHandled = true }
                k == "pagedown" || k == "pgdn" || k == "next" -> { scroll(-600.0, 0.0, false); scrollHandled = true }
                k == "tab" -> s.typeText("\t")
                k == "space" -> s.typeText(" ")
                k == "apps" || k == "contextmenu" -> click("right", false)
                k.length == 1 && !ctrl && !alt && !win -> s.typeText(if ("shift" in mods) k0.uppercase() else k0)
            }
        }
        if (!scrollHandled && tid > 0L) {
            BlackBox.finishTrace(tid, "ok", "Accessibility key('$k0' mods=$mods)", "accessibility(D$did)")
        }
    }

    // ---------------------------------------------------------------- TV Remote / D-Pad
    fun dpad(dir0: String) {
        BlackBox.bump("input.dpad")
        val tid = activeTid
        val dir = dir0.trim().lowercase()
        val st = activeState()
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        when (dir) {
            "vol_up", "volumeup" -> { volume("up"); BlackBox.finishTrace(tid, "ok", "Volume UP", "audio_mgr"); return }
            "vol_down", "volumedown" -> { volume("down"); BlackBox.finishTrace(tid, "ok", "Volume DOWN", "audio_mgr"); return }
            "mute", "volumemute" -> { volume("mute"); BlackBox.finishTrace(tid, "ok", "Volume MUTE", "audio_mgr"); return }
            "playpause", "play_pause", "play", "pause", "next", "prev", "previous", "stop" -> { media(dir); BlackBox.finishTrace(tid, "ok", "Media key $dir", "audio_mgr"); return }
            "notifications", "quick", "power", "screenshot", "split", "lock" -> { globalByName(dir); return }
        }
        val keyCode = when (dir) {
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "ok", "center", "enter" -> KeyEvent.KEYCODE_DPAD_CENTER
            "back" -> KeyEvent.KEYCODE_BACK
            "home" -> KeyEvent.KEYCODE_HOME
            "recents" -> KeyEvent.KEYCODE_APP_SWITCH
            "menu" -> KeyEvent.KEYCODE_MENU
            "ch_up", "page_up", "pgup" -> KeyEvent.KEYCODE_PAGE_UP
            "ch_down", "page_down", "pgdn" -> KeyEvent.KEYCODE_PAGE_DOWN
            else -> 0
        }
        if (keyCode != 0 && Cfg.useRoot && RootBridge.alive) {
            if (st.displayId == 0 || RootBridge.supportsDisplayId) {
                if (rootInjectKey(keyCode, 0, st.displayId, tid)) {
                    lastInjectionBackend = "root_dpad(d=${st.displayId})"
                    clearError()
                    BlackBox.updateTraceRouting(tid, dispLbl, "key=$keyCode", lastInjectionBackend, "dispatched")
                    return
                }
            }
        }
        if (dir == "back" || dir == "home" || dir == "recents") {
            if (globalByName(dir)) return
        }
        val s = svc()
        if (s != null && (st.displayId == Display.DEFAULT_DISPLAY || Build.VERSION.SDK_INT >= 30)) {
            lastInjectionBackend = "acc_dpad(d=${st.displayId})"
            BlackBox.updateTraceRouting(tid, dispLbl, "dpad=$dir", lastInjectionBackend, "dispatched")
            s.dpad(dir, tid)
            return
        }
        if (Cfg.dexPadMode && s != null && (dir == "ok" || dir == "center")) {
            s.padClick("left")
            BlackBox.finishTrace(tid, "ok", "DeX Pad ok click", "dex_pad")
            return
        }
        recordError("D-Pad '$dir' on Display ${st.displayId} requires Root (uid=0) or Accessibility on Phone")
    }

    // ---------------------------------------------------------------- dispatcher
    private fun dispatch(d: JSONObject) {
        when (d.optString("action")) {
            "move" -> doMove(d.optDouble("dx", 0.0), d.optDouble("dy", 0.0))
            "move_abs" -> setCursor(d.optDouble("nx", 0.5).toFloat(), d.optDouble("ny", 0.5).toFloat())
            "click" -> {
                if (d.has("nx") && d.has("ny")) setCursor(d.optDouble("nx").toFloat(), d.optDouble("ny").toFloat())
                else if (d.has("x") && d.has("y")) {
                    val st = activeState()
                    val cw = d.optDouble("ctrl_w", d.optDouble("width", st.width.toDouble()))
                    val ch = d.optDouble("ctrl_h", d.optDouble("height", st.height.toDouble()))
                    val pt = DisplayController.mapCoordinates(d.optDouble("x"), d.optDouble("y"), cw, ch)
                    updateNormalizedCursor(pt[0], pt[1], st)
                }
                click(d.optString("button", "left"), d.optBoolean("double", false))
            }
            "down" -> if (d.optString("button", "left") == "left") down()
            "up" -> if (d.optString("button", "left") == "left") up()
            "scroll" -> {
                val m = mods(d)
                scroll(d.optDouble("dy", 0.0), d.optDouble("dx", 0.0), "ctrl" in m)
            }
            "text" -> {
                val t = d.optString("text", "").take(2000)
                val s = svc()
                if (t.isNotEmpty() && s != null) {
                    s.typeText(t)
                    BlackBox.finishTrace(activeTid, "ok", "Typed ${t.length} chars", "accessibility")
                } else {
                    recordError("Text input requires AccessibilityService ON")
                }
            }
            "key" -> key(d.optString("key", ""), mods(d), d.optInt("count", 1).coerceIn(1, 50))
            "dpad", "remote" -> dpad(d.optString("key", d.optString("dir", "ok")))
            "touch" -> {
                if (d.has("pts")) touch(d.optJSONArray("pts") ?: JSONArray())
                else handleDirectTouch(d)
            }
            "global" -> globalByName(d.optString("what"))
            "volume" -> { volume(d.optString("dir", "up"), d.optInt("val", -1)); BlackBox.finishTrace(activeTid, "ok", "Volume adjusted", "audio_mgr") }
            "media" -> { media(d.optString("cmd", "playpause")); BlackBox.finishTrace(activeTid, "ok", "Media dispatched", "audio_mgr") }
            "dex_pad" -> {
                Cfg.dexPadMode = d.optBoolean("on", !Cfg.dexPadMode)
                if (Cfg.dexPadMode) HostCursorOverlay.hide()
                BlackBox.finishTrace(activeTid, "ok", "dex_pad=${Cfg.dexPadMode}", "cfg")
            }
            "launch", "open_app" -> {
                val pkg = d.optString("package", d.optString("target", ""))
                val (ok, err) = launch(pkg, d.optString("display", ""))
                BlackBox.finishTrace(activeTid, if (ok) "ok" else "error", if (ok) "Launched $pkg" else err, "pkg_mgr")
            }
        }
    }
}
