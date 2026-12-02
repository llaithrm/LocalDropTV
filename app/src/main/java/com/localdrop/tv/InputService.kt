package com.localdrop.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        live.abort()
        main.removeCallbacksAndMessages(null)
        if (inst === this) inst = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        live.abort()
        main.removeCallbacksAndMessages(null)
        if (inst === this) inst = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {
        live.abort()
    }

    private fun targetDisplayId(): Int = if (Screen.running) Screen.captureDisplayId else Util.resolveDisplayId(this)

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
    fun gesture(strokes: List<Stroke>) {
        if (strokes.isEmpty()) return
        main.post {
            try {
                live.abort()
                val mx = maxX()
                val my = maxY()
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
                if (n > 0 && !dispatchGesture(b.build(), cb, main)) lastError = "dispatchGesture refused"
            } catch (e: Exception) {
                lastError = e.toString()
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
            pump()
        }

        fun add(p: FloatArray) {
            if (!active) return
            pending.add(clamp(p))
            pump()
        }

        fun end(p: FloatArray?) {
            if (!active) return
            if (p != null) pending.add(clamp(p))
            up = true
            pump()
        }

        fun abort() {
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

    fun global(action: Int) {
        onMain {
            if (!performGlobalAction(action)) lastError = "global action $action refused"
            else gestures++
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
}
