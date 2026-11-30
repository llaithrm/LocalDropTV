package com.localdrop.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility service = the only way (without root) for an app to touch the screen.
 * The user enables it once in Settings > Accessibility > LocalDrop TV.
 */
class InputService : AccessibilityService() {
    companion object {
        @Volatile var inst: InputService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        inst = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        inst = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        inst = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** One finger: points in screen pixels, start offset and duration in ms. */
    class Stroke(val pts: List<FloatArray>, val startMs: Long, val durMs: Long)

    fun gesture(strokes: List<Stroke>) {
        if (strokes.isEmpty()) return
        val sz = Util.realSize(this)
        val maxX = (sz[0] - 1).toFloat()
        val maxY = (sz[1] - 1).toFloat()
        val b = GestureDescription.Builder()
        var n = 0
        for (s in strokes) {
            if (s.pts.isEmpty()) continue
            if (n >= GestureDescription.getMaxStrokeCount()) break
            val path = Path()
            val p0 = s.pts[0]
            path.moveTo(p0[0].coerceIn(0f, maxX), p0[1].coerceIn(0f, maxY))
            for (i in 1 until s.pts.size) {
                val p = s.pts[i]
                path.lineTo(p[0].coerceIn(0f, maxX), p[1].coerceIn(0f, maxY))
            }
            val start = s.startMs.coerceIn(0L, 50_000L)
            val dur = s.durMs.coerceIn(1L, 55_000L - start)
            b.addStroke(GestureDescription.StrokeDescription(path, start, dur))
            n++
        }
        if (n == 0) return
        val g = b.build()
        main.post {
            try {
                dispatchGesture(g, null, null)
            } catch (_: Exception) {
            }
        }
    }

    fun global(action: Int) {
        main.post { performGlobalAction(action) }
    }

    private fun focused(): AccessibilityNodeInfo? = try {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    } catch (_: Exception) {
        null
    }

    private fun currentText(n: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= 26 && n.isShowingHintText) return ""
        return n.text?.toString() ?: ""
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
        main.post {
            val n = focused() ?: return@post
            if (!n.isEditable) return@post
            val cur = currentText(n)
            var s = n.textSelectionStart
            var e = n.textSelectionEnd
            if (s < 0 || e < 0 || s > cur.length || e > cur.length) {
                s = cur.length
                e = cur.length
            }
            if (s > e) {
                val t = s; s = e; e = t
            }
            setText(n, cur.substring(0, s) + txt + cur.substring(e), s + txt.length)
        }
    }

    fun backspace(forward: Boolean = false) {
        main.post {
            val n = focused() ?: return@post
            if (!n.isEditable) return@post
            val cur = currentText(n)
            if (cur.isEmpty()) return@post
            var s = n.textSelectionStart
            var e = n.textSelectionEnd
            if (s < 0 || e < 0 || s > cur.length || e > cur.length) {
                s = cur.length
                e = cur.length
            }
            if (s > e) {
                val t = s; s = e; e = t
            }
            if (s == e) {
                if (forward) {
                    if (e >= cur.length) return@post
                    e = cur.offsetByCodePoints(e, 1)
                } else {
                    if (s == 0) return@post
                    s = cur.offsetByCodePoints(s, -1)
                }
            }
            setText(n, cur.substring(0, s) + cur.substring(e), s)
        }
    }

    fun moveCaret(delta: Int, toEdge: Boolean = false) {
        main.post {
            val n = focused() ?: return@post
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

    fun selectAll() {
        main.post {
            val n = focused() ?: return@post
            val len = currentText(n).length
            val s = Bundle()
            s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            s.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, s)
        }
    }

    fun nodeAction(action: Int) {
        main.post { focused()?.performAction(action) }
    }

    /** Enter: new line in multi-line fields, otherwise the keyboard's "go/send" (Android 11+). */
    fun enter() {
        main.post {
            val n = focused() ?: return@post
            if (n.isMultiLine) {
                typeText("\n")
            } else if (Build.VERSION.SDK_INT >= 30) {
                n.performAction(android.R.id.accessibilityActionImeEnter)
            }
        }
    }
}
