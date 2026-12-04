package com.localdrop.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility service = the only way (without root) for an app to touch the screen.
 * The user enables it once in Settings > Accessibility > Installed services > LocalDrop TV.
 */
class InputService : AccessibilityService() {
    companion object {
        @Volatile var inst: InputService? = null
            private set
        @Volatile var lastError: String = ""
        @Volatile var gestures = 0
            private set
    }

    private val main = Handler(Looper.getMainLooper())

    private fun ensureInit() {
        try {
            Cfg.init(this)
            BlackBox.init(this)
            Input.init(this)
        } catch (e: Exception) {
            lastError = e.toString()
        }
    }

    private fun onMain(block: () -> Unit) {
        main.post {
            try {
                block()
            } catch (e: Exception) {
                lastError = e.toString()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureInit()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ensureInit()
        inst = this
        lastError = ""
        BlackBox.record("STATE", "ACC_SVC", "AccessibilityService connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        BlackBox.record("STATE", "ACC_SVC", "AccessibilityService unbound")
        live.abort()
        pad.abort()
        hideCursorNow()
        main.removeCallbacksAndMessages(null)
        if (inst === this) inst = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        live.abort()
        pad.abort()
        hideCursorNow()
        main.removeCallbacksAndMessages(null)
        if (inst === this) inst = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {
        live.abort()
        pad.abort()
    }

    private fun targetDisplayId(): Int {
        if (Build.VERSION.SDK_INT < 30) return Display.DEFAULT_DISPLAY
        return DisplayController.state.displayId
    }

    private fun newBuilder(): GestureDescription.Builder {
        val b = GestureDescription.Builder()
        val did = targetDisplayId()
        if (did != android.view.Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= 30) {
            try {
                b.setDisplayId(did)
            } catch (_: Exception) {
            }
        }
        return b
    }

    private fun maxX() = (Util.displaySize(this, targetDisplayId())[0] - 1).coerceAtLeast(1).toFloat()
    private fun maxY() = (Util.displaySize(this, targetDisplayId())[1] - 1).coerceAtLeast(1).toFloat()

    /** One finger: points in screen pixels, start offset and duration in ms. */
    class Stroke(val pts: List<FloatArray>, val startMs: Long, val durMs: Long)

    private val cb = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            gestures++
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            lastError = "gesture cancelled"
        }
    }

    /** A complete gesture (all fingers known): taps, clicks, swipes, pinches. */
    fun gesture(strokes: List<Stroke>, tid: Long = 0L) {
        if (strokes.isEmpty()) return
        val startMs = SystemClock.uptimeMillis()
        main.post {
            try {
                live.abort()
                val mx = maxX()
                val my = maxY()
                val did = targetDisplayId()
                val b = newBuilder()
                var n = 0
                for (s in strokes) {
                    if (s.pts.isEmpty()) continue
                    if (n >= GestureDescription.getMaxStrokeCount()) break
                    val path = Path()
                    val p0 = s.pts[0]
                    path.moveTo(p0[0].coerceIn(0f, mx), p0[1].coerceIn(0f, my))
                    for (i in 1 until s.pts.size) {
                        val p = s.pts[i]
                        path.lineTo(p[0].coerceIn(0f, mx), p[1].coerceIn(0f, my))
                    }
                    val start = s.startMs.coerceIn(0L, 50_000L)
                    val dur = s.durMs.coerceIn(1L, 55_000L - start)
                    b.addStroke(GestureDescription.StrokeDescription(path, start, dur))
                    n++
                }
                if (n <= 0) {
                    if (tid > 0L) BlackBox.finishTrace(tid, "dropped", "Empty Accessibility gesture strokes")
                    return@post
                }
                val callback = if (tid > 0L) {
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            gestures++
                            val dt = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L)
                            BlackBox.finishTrace(tid, "ok", "Accessibility dispatchGesture(D$did) -> onCompleted (${dt}ms)")
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            lastError = "gesture cancelled"
                            val dt = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L)
                            BlackBox.record("W", "ACC_GESTURE", "Gesture cancelled by Android OS", "display" to did, "ms" to dt)
                            BlackBox.finishTrace(tid, "cancelled", "Accessibility dispatchGesture(D$did) -> onCancelled after ${dt}ms")
                        }
                    }
                } else cb
                if (!dispatchGesture(b.build(), callback, main)) {
                    lastError = "dispatchGesture refused"
                    BlackBox.record("W", "ACC_GESTURE", "dispatchGesture refused", "display" to did)
                    if (tid > 0L) BlackBox.finishTrace(tid, "rejected", "Accessibility dispatchGesture(D$did) returned false (refused)")
                }
            } catch (e: Exception) {
                lastError = e.toString()
                if (tid > 0L) BlackBox.finishTrace(tid, "failed", "Accessibility gesture exc: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------ live finger
    /**
     * One finger that follows the remote finger while it moves (Android 8+):
     * the stroke is sent in short pieces chained with continueStroke(), each piece
     * starting exactly where the last one ended, the next one only after the last one
     * finished. If Android cancels it once, live mode is switched off for this run
     * and gestures are replayed when the finger lifts instead.
     */
    inner class Live {
        private var desc: GestureDescription.StrokeDescription? = null
        private var lastEnd: FloatArray? = null
        private val pending = ArrayList<FloatArray>()
        private var busy = false
        private var up = false
        private var active = false
        private var lastTime = 0L
        private var wiggle = false
        private val idleWatchdog = Runnable { abortSafely() }
        @Volatile var broken = false

        val isActive: Boolean get() = active

        fun begin(p: FloatArray) {
            abort()
            active = true
            up = false
            pending.clear()
            pending.add(clamp(p))
            lastEnd = null
            desc = null
            lastTime = SystemClock.uptimeMillis()
            main.removeCallbacks(idleWatchdog)
            main.postDelayed(idleWatchdog, 1600L)
            pump()
        }

        fun add(p: FloatArray) {
            if (!active) return
            main.removeCallbacks(idleWatchdog)
            main.postDelayed(idleWatchdog, 1600L)
            pending.add(clamp(p))
            pump()
        }

        fun end(p: FloatArray?) {
            main.removeCallbacks(idleWatchdog)
            if (!active) return
            if (p != null) pending.add(clamp(p))
            up = true
            pump()
        }

        fun abortSafely() {
            main.removeCallbacks(idleWatchdog)
            if (!active) {
                abort()
                return
            }
            BlackBox.bump("acc.live_watchdog")
            if (busy) {
                main.postDelayed(idleWatchdog, 80L)
            } else if (desc != null && lastEnd != null) {
                end(lastEnd)
            } else {
                abort()
            }
        }

        fun abort() {
            main.removeCallbacks(idleWatchdog)
            val prev = desc
            val le = lastEnd
            if (prev != null && le != null && !busy) {
                try {
                    val endPath = Path().apply {
                        moveTo(le[0], le[1])
                        lineTo(le[0], (le[1] + 0.5f).coerceAtMost(maxY()))
                    }
                    val endStroke = prev.continueStroke(endPath, 0, 16, false)
                    dispatchGesture(newBuilder().addStroke(endStroke).build(), null, main)
                } catch (_: Exception) {
                }
            }
            active = false
            pending.clear()
            desc = null
            lastEnd = null
            busy = false
        }

        private fun clamp(p: FloatArray) = floatArrayOf(p[0].coerceIn(0f, maxX()), p[1].coerceIn(0f, maxY()))

        private fun pump() {
            if (!active || busy || inst !== this@InputService) return
            val now = SystemClock.uptimeMillis()
            val pts = ArrayList<FloatArray>()
            val le = lastEnd
            if (le != null) pts.add(le)
            pts.addAll(pending)
            pending.clear()
            if (pts.isEmpty()) return
            if (pts.size == 1) {
                // finger held still: a tiny piece keeps it down (a zero-length path is refused)
                val q = pts[0]
                wiggle = !wiggle
                pts.add(floatArrayOf(q[0], (q[1] + if (wiggle) 0.5f else -0.5f).coerceIn(0f, maxY())))
            }
            val path = Path()
            path.moveTo(pts[0][0], pts[0][1])
            for (i in 1 until pts.size) path.lineTo(pts[i][0], pts[i][1])
            val dur = (now - lastTime).coerceIn(16L, 250L)
            lastTime = now
            val cont = !up
            val prev = desc
            val d = try {
                if (prev == null) GestureDescription.StrokeDescription(path, 0, dur, cont)
                else prev.continueStroke(path, 0, dur, cont)
            } catch (e: Exception) {
                lastError = e.toString()
                broken = true
                abort()
                return
            }
            desc = d
            lastEnd = pts[pts.size - 1]
            busy = true
            val ok = try {
                dispatchGesture(newBuilder().addStroke(d).build(), object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        busy = false
                        gestures++
                        if (!active || inst !== this@InputService) return
                        if (up && pending.isEmpty()) {
                            active = false
                            desc = null
                            lastEnd = null
                            return
                        }
                        if (pending.isEmpty() && !up) {
                            // nothing new yet: wait a moment, then keep the finger down
                            main.postDelayed({
                                try {
                                    pump()
                                } catch (e: Exception) {
                                    lastError = e.toString()
                                    abort()
                                }
                            }, 30)
                        } else {
                            try {
                                pump()
                            } catch (e: Exception) {
                                lastError = e.toString()
                                abort()
                            }
                        }
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        busy = false
                        if (active) {
                            lastError = "live stroke cancelled"
                            broken = true
                        }
                        abort()
                    }
                }, main)
            } catch (e: Exception) {
                lastError = e.toString()
                false
            }
            if (!ok) {
                busy = false
                broken = true
                abort()
            }
        }
    }

    val live = Live()

    /** Live mode can be used: Android 8+, setting on, and it never failed in this run. */
    fun liveUsable(): Boolean {
        ensureInit()
        return Build.VERSION.SDK_INT >= 26 && Cfg.liveTouch && !live.broken
    }

    fun liveBegin(p: FloatArray) = onMain { live.begin(p) }
    fun liveAdd(p: FloatArray) = onMain { live.add(p) }
    fun liveEnd(p: FloatArray?) = onMain { live.end(p) }

    fun global(action: Int, tid: Long = 0L) {
        onMain {
            val ok = performGlobalAction(action)
            if (!ok) {
                lastError = "global action $action refused"
                BlackBox.record("W", "ACC_GLOBAL", lastError, "action" to action)
                if (tid > 0L) BlackBox.finishTrace(tid, "failed", "Accessibility performGlobalAction($action) refused")
            } else {
                gestures++
                if (tid > 0L) BlackBox.finishTrace(tid, "ok", "Accessibility performGlobalAction($action) -> true")
            }
        }
    }

    // ------------------------------------------------------------------ text
    private fun focused(): AccessibilityNodeInfo? = try {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    } catch (_: Exception) {
        null
    }

    private fun currentText(n: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= 26 && n.isShowingHintText) return ""
        return n.text?.toString() ?: ""
    }

    private fun selection(n: AccessibilityNodeInfo, cur: String): IntArray {
        var s = n.textSelectionStart
        var e = n.textSelectionEnd
        if (s < 0 || e < 0 || s > cur.length || e > cur.length) {
            s = cur.length
            e = cur.length
        }
        return if (s <= e) intArrayOf(s, e) else intArrayOf(e, s)
    }

    private fun setText(n: AccessibilityNodeInfo, text: String, caret: Int) {
        val a = Bundle()
        a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a)
        val s = Bundle()
        val c = caret.coerceIn(0, text.length)
        s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, c)
        s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, c)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, s)
    }

    /** Types into the focused text field (replaces the selection, like a keyboard). */
    fun typeText(txt: String) {
        onMain {
            val n = focused()
            if (n == null) {
                lastError = "no focused text field"
            } else if (n.isEditable) {
                val cur = currentText(n)
                val sel = selection(n, cur)
                setText(n, cur.substring(0, sel[0]) + txt + cur.substring(sel[1]), sel[0] + txt.length)
            }
        }
    }

    fun backspace(forward: Boolean = false) {
        onMain {
            val n = focused()
            if (n != null && n.isEditable) {
                val cur = currentText(n)
                if (cur.isNotEmpty()) {
                    val sel = selection(n, cur)
                    var s = sel[0]
                    var e = sel[1]
                    if (s == e) {
                        if (forward) {
                            if (e < cur.length) e = cur.offsetByCodePoints(e, 1)
                        } else {
                            if (s > 0) s = cur.offsetByCodePoints(s, -1)
                        }
                    }
                    if (s != e) setText(n, cur.substring(0, s) + cur.substring(e), s)
                }
            }
        }
    }

    fun moveCaret(delta: Int, toEdge: Boolean = false) {
        onMain {
            val n = focused()
            if (n != null) {
                val cur = currentText(n)
                var c = n.textSelectionEnd
                if (c < 0 || c > cur.length) c = cur.length
                c = if (toEdge) (if (delta < 0) 0 else cur.length) else (c + delta).coerceIn(0, cur.length)
                val s = Bundle()
                s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, c)
                s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, c)
                n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, s)
            }
        }
    }

    fun selectAll() {
        onMain {
            val n = focused()
            if (n != null) {
                val len = currentText(n).length
                val s = Bundle()
                s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, s)
            }
        }
    }

    fun nodeAction(action: Int) {
        onMain { focused()?.performAction(action) }
    }

    /** Enter: new line in multi-line fields, otherwise the keyboard's "go / send" (Android 11+). */
    fun enter() {
        onMain {
            val n = focused()
            if (n != null) {
                if (n.isMultiLine) {
                    typeText("\n")
                } else if (Build.VERSION.SDK_INT >= 30) {
                    n.performAction(android.R.id.accessibilityActionImeEnter)
                } else {
                    typeText("\n")
                }
            }
        }
    }

    // ------------------------------------------------------------------ host mouse cursor overlay
    private class CursorSprite(ctx: Context) : View(ctx) {
        var pulse = false
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
            strokeJoin = Paint.Join.ROUND
        }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(14, 165, 233)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val arrow = Path()

        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val ox = 6f * d
            val oy = 6f * d
            if (pulse) c.drawCircle(ox, oy, 7f * d, ring)
            arrow.reset()
            arrow.moveTo(ox, oy)
            arrow.lineTo(ox, oy + 19f * d)
            arrow.lineTo(ox + 4.8f * d, oy + 14.5f * d)
            arrow.lineTo(ox + 8.6f * d, oy + 22f * d)
            arrow.lineTo(ox + 11.4f * d, oy + 20.6f * d)
            arrow.lineTo(ox + 7.6f * d, oy + 13.5f * d)
            arrow.lineTo(ox + 13.5f * d, oy + 13.5f * d)
            arrow.close()
            c.drawPath(arrow, fill)
            c.drawPath(arrow, edge)
        }
    }

    private var cursorWm: WindowManager? = null
    private var cursorView: CursorSprite? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var cursorDispId = -1
    private val hideCursorTask = Runnable { hideCursorNow() }
    private val clearPulseTask = Runnable {
        cursorView?.let {
            it.pulse = false
            it.invalidate()
        }
    }

    private fun hideCursorNow() {
        main.removeCallbacks(hideCursorTask)
        main.removeCallbacks(clearPulseTask)
        val v = cursorView ?: return
        cursorView = null
        try {
            cursorWm?.removeViewImmediate(v)
        } catch (_: Exception) {
        }
        cursorWm = null
        cursorLp = null
        cursorDispId = -1
    }

    fun hideCursor() {
        onMain { hideCursorNow() }
    }

    fun showCursor(nx: Float, ny: Float, pulse: Boolean) {
        onMain {
            if (inst !== this) return@onMain
            val did = targetDisplayId()
            // Never attach overlay via createDisplayContext on secondary/DeX displays (Samsung Android 8/9 freeze risk)
            if (did != Display.DEFAULT_DISPLAY) {
                hideCursorNow()
                return@onMain
            }
            if (cursorView != null && cursorDispId != did) hideCursorNow()
            val sz = Util.displaySize(this, Display.DEFAULT_DISPLAY)
            val d = resources.displayMetrics.density
            val off = (6f * d).toInt()
            val px = (nx.coerceIn(0f, 1f) * (sz[0] - 1)).toInt() - off
            val py = (ny.coerceIn(0f, 1f) * (sz[1] - 1)).toInt() - off

            if (cursorView == null) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val box = (36f * d).toInt().coerceAtLeast(48)
                @Suppress("DEPRECATION")
                val lp = WindowManager.LayoutParams(
                    box,
                    box,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = px
                    y = py
                }
                val v = CursorSprite(this)
                v.pulse = pulse
                val added = try {
                    wm.addView(v, lp)
                    true
                } catch (_: Exception) {
                    false
                }
                if (added) {
                    cursorView = v
                    cursorWm = wm
                    cursorLp = lp
                    cursorDispId = Display.DEFAULT_DISPLAY
                }
            } else {
                val lp = cursorLp
                val v = cursorView
                val wm = cursorWm
                if (lp != null && v != null && wm != null) {
                    lp.x = px
                    lp.y = py
                    v.pulse = pulse
                    v.invalidate()
                    try {
                        wm.updateViewLayout(v, lp)
                    } catch (_: Exception) {
                        hideCursorNow()
                    }
                }
            }

            main.removeCallbacks(hideCursorTask)
            main.postDelayed(hideCursorTask, 4000)
            if (pulse) {
                main.removeCallbacks(clearPulseTask)
                main.postDelayed(clearPulseTask, 220)
            }
        }
    }

    // ------------------------------------------------------------------ DeX Touchpad Relay (Display 0)
    /**
     * When Samsung DeX Touchpad is open on Display 0 (phone screen), swipes and taps on Display 0
     * move and click Samsung's native DeX mouse cursor on the external DeX monitor.
     */
    inner class Pad {
        private var desc: GestureDescription.StrokeDescription? = null
        private var curX = 0f
        private var curY = 0f
        private var active = false
        private var busy = false
        private var pendingDx = 0f
        private var pendingDy = 0f
        private var lastTime = 0L
        private var dragHold = false
        private val liftTask = Runnable { lift() }

        private fun d0Size(): IntArray = Util.displaySize(this@InputService, Display.DEFAULT_DISPLAY)

        fun move(dx: Float, dy: Float) {
            if (!dx.isFinite() || !dy.isFinite()) return
            pendingDx += dx
            pendingDy += dy
            main.removeCallbacks(liftTask)
            main.postDelayed(liftTask, 450)
            pump(false)
        }

        fun drag(down: Boolean) {
            abort()
            dragHold = down
            if (down) {
                val s = d0Size()
                curX = s[0] / 2f
                curY = s[1] / 2f
                val tap = Path().apply { moveTo(curX, curY) }
                try {
                    dispatchGesture(
                        GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(tap, 0, 40, false)).build(),
                        null,
                        main,
                    )
                    main.postDelayed({
                        if (!dragHold) return@postDelayed
                        val hold = Path().apply {
                            moveTo(curX, curY)
                            lineTo(curX, (curY + 1f).coerceAtMost(s[1] - 1f))
                        }
                        try {
                            val s2 = GestureDescription.StrokeDescription(hold, 0, 80, true)
                            desc = s2
                            active = true
                            busy = true
                            lastTime = SystemClock.uptimeMillis()
                            main.removeCallbacks(liftTask)
                            main.postDelayed(liftTask, 2000L)
                            if (!dispatchGesture(GestureDescription.Builder().addStroke(s2).build(), cbPad, main)) abort()
                        } catch (_: Exception) {
                            abort()
                        }
                    }, 100)
                } catch (_: Exception) {
                    abort()
                }
            }
        }

        fun click(button: String) {
            abort()
            val s = d0Size()
            val cx = s[0] / 2f
            val cy = s[1] / 2f
            try {
                val b = GestureDescription.Builder()
                when (button) {
                    "middle" -> {
                        if (!performGlobalAction(GLOBAL_ACTION_BACK)) lastError = "back refused"
                        return
                    }
                    "right" -> {
                        val p1 = Path().apply { moveTo((cx - 45f).coerceAtLeast(1f), cy) }
                        val p2 = Path().apply { moveTo((cx + 45f).coerceAtMost(s[0] - 2f), cy) }
                        b.addStroke(GestureDescription.StrokeDescription(p1, 0, 50))
                        b.addStroke(GestureDescription.StrokeDescription(p2, 0, 50))
                    }
                    else -> {
                        val p = Path().apply { moveTo(cx, cy) }
                        b.addStroke(GestureDescription.StrokeDescription(p, 0, 45))
                    }
                }
                if (!dispatchGesture(b.build(), cb, main)) lastError = "padClick refused"
            } catch (e: Exception) {
                lastError = e.toString()
            }
        }

        fun scroll(dy: Float, dx: Float) {
            abort()
            val s = d0Size()
            val w = s[0].toFloat()
            val h = s[1].toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val sy = dy.coerceIn(-h * 0.35f, h * 0.35f)
            val sx = dx.coerceIn(-w * 0.35f, w * 0.35f)
            if (Math.abs(sy) < 2f && Math.abs(sx) < 2f) return
            val x1 = (cx - 45f).coerceIn(10f, w - 10f)
            val x2 = (cx + 45f).coerceIn(10f, w - 10f)
            val p1 = Path().apply {
                moveTo(x1, cy)
                lineTo((x1 + sx).coerceIn(5f, w - 5f), (cy + sy).coerceIn(5f, h - 5f))
            }
            val p2 = Path().apply {
                moveTo(x2, cy)
                lineTo((x2 + sx).coerceIn(5f, w - 5f), (cy + sy).coerceIn(5f, h - 5f))
            }
            try {
                val b = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(p1, 0, 220))
                    .addStroke(GestureDescription.StrokeDescription(p2, 0, 220))
                dispatchGesture(b.build(), cb, main)
            } catch (_: Exception) {
            }
        }

        private fun lift() {
            main.removeCallbacks(liftTask)
            if (!active) return
            dragHold = false
            pump(true)
        }

        fun abort() {
            main.removeCallbacks(liftTask)
            val prev = desc
            if (prev != null && !busy) {
                try {
                    val s = d0Size()
                    val endPath = Path().apply {
                        moveTo(curX, curY)
                        lineTo(curX, (curY + 0.5f).coerceAtMost(s[1] - 2f))
                    }
                    val endStroke = prev.continueStroke(endPath, 0, 16, false)
                    dispatchGesture(GestureDescription.Builder().addStroke(endStroke).build(), null, main)
                } catch (_: Exception) {
                }
            }
            active = false
            busy = false
            dragHold = false
            desc = null
            pendingDx = 0f
            pendingDy = 0f
        }

        private val cbPad = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                busy = false
                gestures++
                if (!active) return
                if (pendingDx != 0f || pendingDy != 0f) pump(false)
            }

            override fun onCancelled(g: GestureDescription?) {
                abort()
            }
        }

        private fun pump(endNow: Boolean) {
            if (busy || Build.VERSION.SDK_INT < 26) return
            val s = d0Size()
            val w = s[0].toFloat()
            val h = s[1].toFloat()
            val margin = 60f
            if (!active) {
                if (endNow || (Math.abs(pendingDx) < 0.5f && Math.abs(pendingDy) < 0.5f)) return
                curX = w / 2f
                curY = h / 2f
                active = true
                desc = null
                lastTime = SystemClock.uptimeMillis()
            }
            val nx = (curX + pendingDx).coerceIn(margin, (w - margin).coerceAtLeast(margin + 1f))
            val ny = (curY + pendingDy).coerceIn(margin, (h - margin).coerceAtLeast(margin + 1f))
            val hitEdge = nx <= margin + 1f || nx >= w - margin - 1f || ny <= margin + 1f || ny >= h - margin - 1f
            pendingDx = 0f
            pendingDy = 0f
            val path = Path()
            path.moveTo(curX, curY)
            if (Math.abs(nx - curX) < 0.5f && Math.abs(ny - curY) < 0.5f) {
                path.lineTo(curX, (curY + 0.5f).coerceAtMost(h - 2f))
            } else {
                path.lineTo(nx, ny)
            }
            curX = nx
            curY = ny
            val now = SystemClock.uptimeMillis()
            val dur = (now - lastTime).coerceIn(16L, 120L)
            lastTime = now
            val cont = !endNow && !hitEdge
            val prev = desc
            val d = try {
                if (prev == null) GestureDescription.StrokeDescription(path, 0, dur, true)
                else prev.continueStroke(path, 0, dur, cont)
            } catch (_: Exception) {
                abort()
                return
            }
            desc = if (cont) d else null
            if (!cont) active = false
            busy = true
            val ok = try {
                dispatchGesture(GestureDescription.Builder().addStroke(d).build(), cbPad, main)
            } catch (_: Exception) {
                false
            }
            if (!ok) abort()
        }
    }

    private val pad = Pad()
    fun padMove(dx: Float, dy: Float) = onMain { pad.move(dx, dy) }
    fun padClick(button: String) = onMain { pad.click(button) }
    fun padScroll(dy: Float, dx: Float) = onMain { pad.scroll(dy, dx) }
    fun padDrag(down: Boolean) = onMain { pad.drag(down) }
    fun abortActiveGestures() = onMain { live.abortSafely(); pad.abort() }

    // ------------------------------------------------------------------ D-Pad / TV Remote fallback (Phone / No-Root)
    private fun findFirstFocusable(n: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (n == null || depth > 14) return null
        if (n.isFocusable || n.isClickable) return n
        for (i in 0 until n.childCount) {
            val hit = findFirstFocusable(n.getChild(i), depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    fun dpad(dir: String, tid: Long = 0L) {
        onMain {
            val root = rootInActiveWindow
            when (dir.lowercase()) {
                "back" -> { global(GLOBAL_ACTION_BACK, tid); return@onMain }
                "home" -> { global(GLOBAL_ACTION_HOME, tid); return@onMain }
                "recents" -> { global(GLOBAL_ACTION_RECENTS, tid); return@onMain }
                "notifications" -> { global(GLOBAL_ACTION_NOTIFICATIONS, tid); return@onMain }
                "quick" -> { global(GLOBAL_ACTION_QUICK_SETTINGS, tid); return@onMain }
                "ok", "center", "enter" -> {
                    val cur = root?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                        ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (cur != null) {
                        if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            gestures++
                            if (tid > 0L) BlackBox.finishTrace(tid, "ok", "Accessibility focused node ACTION_CLICK -> true")
                            return@onMain
                        }
                        val b = android.graphics.Rect()
                        cur.getBoundsInScreen(b)
                        if (!b.isEmpty) {
                            gesture(listOf(Stroke(listOf(floatArrayOf(b.exactCenterX(), b.exactCenterY())), 0, 45)), tid)
                            return@onMain
                        }
                    }
                    enter()
                    if (tid > 0L) BlackBox.finishTrace(tid, "ok", "Accessibility dpad ok -> IME enter fallback")
                    return@onMain
                }
            }
            val fdir = when (dir.lowercase()) {
                "up" -> View.FOCUS_UP
                "down" -> View.FOCUS_DOWN
                "left" -> View.FOCUS_LEFT
                "right" -> View.FOCUS_RIGHT
                else -> {
                    if (tid > 0L) BlackBox.finishTrace(tid, "dropped", "Unsupported D-Pad dir '$dir'")
                    return@onMain
                }
            }
            val cur = root?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstFocusable(root)
            val next = try { cur?.focusSearch(fdir) } catch (_: Exception) { null }
            if (next != null && next !== cur) {
                next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                gestures++
                if (tid > 0L) BlackBox.finishTrace(tid, "ok", "Accessibility focusSearch($dir) -> focused next node")
                return@onMain
            }
            if (cur != null && (root?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) == null)) {
                cur.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                cur.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                gestures++
                if (tid > 0L) BlackBox.finishTrace(tid, "ok", "Accessibility focusSearch($dir) -> focused root node")
                return@onMain
            }
            // Fallback directional swipe on content if window has no focusable nodes
            val sz = Util.displaySize(this, Display.DEFAULT_DISPLAY)
            val cx = sz[0] * 0.5f
            val cy = sz[1] * 0.5f
            val dx = sz[0] * 0.22f
            val dy = sz[1] * 0.20f
            val pts = when (fdir) {
                View.FOCUS_UP -> listOf(floatArrayOf(cx, cy - dy), floatArrayOf(cx, cy + dy))
                View.FOCUS_DOWN -> listOf(floatArrayOf(cx, cy + dy), floatArrayOf(cx, cy - dy))
                View.FOCUS_LEFT -> listOf(floatArrayOf(cx - dx, cy), floatArrayOf(cx + dx, cy))
                else -> listOf(floatArrayOf(cx + dx, cy), floatArrayOf(cx - dx, cy))
            }
            gesture(listOf(Stroke(pts, 0, 180)), tid)
        }
    }
}
