package com.localdrop.tv

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Turns remote-input messages (the LocalDrop protocol, also used by the web page)
 * into Android gestures:
 *   move / move_abs  -> a virtual cursor (drawn by the viewer)
 *   click            -> tap (right = long press, middle = Back)
 *   down / up        -> press, drag (live), release
 *   scroll           -> swipe (Ctrl + wheel = pinch zoom)
 *   touch            -> real fingers: one finger follows live, several are replayed on lift
 *   text / key       -> typing into the focused field, DeX-style shortcuts
 *   global           -> back, home, recents, notifications, quick settings, power, lock, screenshot, split
 */
object Input {
    @Volatile var cx = 0.5f
        private set
    @Volatile var cy = 0.5f
        private set
    @Volatile var curVer = 1
        private set
    @Volatile var received = 0
        private set

    private var appCtx: Context? = null
    private val exec = Executors.newSingleThreadScheduledExecutor()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    val available: Boolean get() = InputService.inst != null

    private fun svc(): InputService? = InputService.inst

    private fun size(): IntArray {
        val c = appCtx ?: return intArrayOf(1080, 1920, 320)
        val did = if (Screen.running) Screen.captureDisplayId else Util.resolveDisplayId(c)
        return Util.displaySize(c, did)
    }

    private fun now(): Long = SystemClock.uptimeMillis()

    fun handle(d: JSONObject) {
        received++
        exec.execute {
            try {
                dispatch(d)
            } catch (e: Exception) {
                InputService.lastError = e.toString()
            }
        }
    }

    fun moveRel(dx: Double, dy: Double) {
        received++
        exec.execute { doMove(dx, dy) }
    }

    private fun setCursor(x: Float, y: Float) {
        val nx = x.coerceIn(0f, 1f)
        val ny = y.coerceIn(0f, 1f)
        if (nx != cx || ny != cy) {
            cx = nx
            cy = ny
            curVer++
            if (dragging) {
                val p = cursorPx()
                if (dragLive) svc()?.liveAdd(p) else dragPts.add(p)
            }
        }
    }

    private fun doMove(dx: Double, dy: Double) {
        if (!dx.isFinite() || !dy.isFinite()) return
        val s = size()
        setCursor(cx + (dx / s[0]).toFloat(), cy + (dy / s[1]).toFloat())
    }

    private fun cursorPx(): FloatArray {
        val s = size()
        return floatArrayOf(cx * (s[0] - 1), cy * (s[1] - 1))
    }

    // ---------------------------------------------------------------- mouse buttons
    private var dragging = false
    private var dragLive = false
    private val dragPts = ArrayList<FloatArray>()
    private var dragT0 = 0L

    private fun tap(p: FloatArray, durMs: Long = 50) {
        svc()?.gesture(listOf(InputService.Stroke(listOf(p), 0, durMs)))
    }

    private fun click(button: String, double: Boolean) {
        val s = svc() ?: return
        val p = cursorPx()
        when (button) {
            "right" -> s.gesture(listOf(InputService.Stroke(listOf(p), 0, 650)))
            "middle" -> s.global(AccessibilityService.GLOBAL_ACTION_BACK)
            else -> if (double) {
                s.gesture(listOf(InputService.Stroke(listOf(p), 0, 40), InputService.Stroke(listOf(p), 120, 40)))
            } else {
                tap(p)
            }
        }
    }

    private fun down() {
        val s = svc() ?: return
        dragging = true
        dragT0 = now()
        dragPts.clear()
        val p = cursorPx()
        dragLive = s.liveUsable()
        if (dragLive) s.liveBegin(p) else dragPts.add(p)
    }

    private fun up() {
        if (!dragging) return
        dragging = false
        val s = svc() ?: return
        if (dragLive) {
            s.liveEnd(cursorPx())
            return
        }
        val pts = ArrayList(dragPts)
        dragPts.clear()
        if (pts.isEmpty()) return
        val held = now() - dragT0
        val first = pts[0]
        val last = pts[pts.size - 1]
        val moved = Math.hypot((last[0] - first[0]).toDouble(), (last[1] - first[1]).toDouble())
        if (moved < 8) {
            tap(first, if (held > 450) held.coerceAtMost(3000) else 50)
            return
        }
        s.gesture(listOf(InputService.Stroke(thin(pts, 80), 0, held.coerceIn(120, 10_000))))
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

    private fun scroll(dy: Double, dx: Double, ctrl: Boolean) {
        if (ctrl) {
            zoomAcc += dy
        } else {
            scrollY += dy
            scrollX += dx
        }
        if (scrollJob == null) scrollJob = exec.schedule({ flushScroll() }, 90, TimeUnit.MILLISECONDS)
    }

    private fun flushScroll() {
        scrollJob = null
        val s = svc()
        if (s == null) {
            scrollY = 0.0
            scrollX = 0.0
            zoomAcc = 0.0
            return
        }
        val sz = size()
        val w = sz[0].toFloat()
        val h = sz[1].toFloat()
        val p = cursorPx()
        if (zoomAcc != 0.0) {
            // two fingers around the cursor, apart = zoom in
            val d = (zoomAcc / 120.0 * 0.08 * minOf(w, h)).toFloat().coerceIn(-0.35f * w, 0.35f * w)
            zoomAcc = 0.0
            val gap0 = if (d > 0) 0.05f * w else 0.05f * w - d
            val gap1 = (gap0 + d).coerceAtLeast(0.02f * w)
            s.gesture(listOf(
                InputService.Stroke(listOf(floatArrayOf(p[0] - gap0, p[1]), floatArrayOf(p[0] - gap1, p[1])), 0, 280),
                InputService.Stroke(listOf(floatArrayOf(p[0] + gap0, p[1]), floatArrayOf(p[0] + gap1, p[1])), 0, 280),
            ))
            return
        }
        // wheel: +120 = one notch up = content moves down = finger moves down
        val ddy = (scrollY / 120.0 * 0.12 * h).toFloat().coerceIn(-0.7f * h, 0.7f * h)
        val ddx = (-scrollX / 120.0 * 0.12 * w).toFloat().coerceIn(-0.7f * w, 0.7f * w)
        scrollY = 0.0
        scrollX = 0.0
        if (Math.abs(ddy) < 2 && Math.abs(ddx) < 2) return
        var x0 = p[0]
        var y0 = p[1]
        if (y0 + ddy > h - 2) y0 = h - 2 - ddy
        if (y0 + ddy < 1) y0 = 1 - ddy
        if (x0 + ddx > w - 2) x0 = w - 2 - ddx
        if (x0 + ddx < 1) x0 = 1 - ddx
        s.gesture(listOf(InputService.Stroke(listOf(floatArrayOf(x0, y0), floatArrayOf(x0 + ddx, y0 + ddy)), 0, 260)))
    }

    // ---------------------------------------------------------------- real touch
    private class Finger {
        val pts = ArrayList<FloatArray>()
        val ts = ArrayList<Long>()
        var up = false
    }

    private val fingers = LinkedHashMap<String, Finger>()
    private var touchT0 = 0L
    private var touchLast = 0L
    private var touchJob: ScheduledFuture<*>? = null
    private var liveId: String? = null     // the finger followed live (single-finger gesture)
    private var multi = false              // a second finger joined: replay everything on lift

    private fun touch(pts: JSONArray) {
        val s = svc() ?: return
        val sz = size()
        val t = now()
        for (i in 0 until minOf(pts.length(), 10)) {
            val p = pts.optJSONObject(i) ?: continue
            val id = p.optString("id", "0")
            val st = p.optString("s", "m")
            val x = p.optDouble("x", Double.NaN)
            val y = p.optDouble("y", Double.NaN)
            if (!x.isFinite() || !y.isFinite()) continue
            val px = floatArrayOf((x.coerceIn(0.0, 1.0) * (sz[0] - 1)).toFloat(), (y.coerceIn(0.0, 1.0) * (sz[1] - 1)).toFloat())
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
                    // the live finger cannot be joined by another one: end it, replay all on lift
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
        setCursor(cx, cy)
        touchLast = t
        if (fingers.isNotEmpty() && fingers.values.all { it.up }) {
            finishTouch()
        } else if (touchJob == null && fingers.isNotEmpty()) {
            touchJob = exec.schedule({ touchWatchdog() }, 1500, TimeUnit.MILLISECONDS)
        }
    }

    /** A finger that never reported "up" (page closed, network lost) must not stay down. */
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

    private fun finishTouch() {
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
        if (lastPt != null) {
            val sz = size()
            cx = (lastPt[0] / sz[0]).coerceIn(0f, 1f)
            cy = (lastPt[1] / sz[1]).coerceIn(0f, 1f)
            curVer++
        }
        if (list.isNotEmpty()) svc()?.gesture(list)
    }

    // ---------------------------------------------------------------- global actions
    fun globalByName(what: String): Boolean {
        val s = svc() ?: return false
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
        s.global(a)
        return true
    }

    // ---------------------------------------------------------------- keys
    private fun mods(d: JSONObject): Set<String> {
        val a = d.optJSONArray("mods") ?: return emptySet()
        val out = HashSet<String>()
        for (i in 0 until a.length()) out.add(a.optString(i).lowercase())
        return out
    }

    private fun key(k0: String, mods: Set<String>, count: Int) {
        val s = svc() ?: return
        val k = k0.lowercase()
        val ctrl = "ctrl" in mods || "control" in mods
        val alt = "alt" in mods
        val win = "win" in mods || "meta" in mods || "lwin" in mods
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
                k == "up" || k == "arrowup" -> scroll(120.0, 0.0, false)
                k == "down" || k == "arrowdown" -> scroll(-120.0, 0.0, false)
                k == "pageup" || k == "pgup" || k == "prior" -> scroll(600.0, 0.0, false)
                k == "pagedown" || k == "pgdn" || k == "next" -> scroll(-600.0, 0.0, false)
                k == "tab" -> s.typeText("\t")
                k == "space" -> s.typeText(" ")
                k == "apps" || k == "contextmenu" -> click("right", false)
                k.length == 1 && !ctrl && !alt && !win -> s.typeText(if ("shift" in mods) k0.uppercase() else k0)
            }
        }
    }

    // ---------------------------------------------------------------- dispatcher
    private fun dispatch(d: JSONObject) {
        when (d.optString("action")) {
            "move" -> doMove(d.optDouble("dx", 0.0), d.optDouble("dy", 0.0))
            "move_abs" -> setCursor(d.optDouble("nx", 0.5).toFloat(), d.optDouble("ny", 0.5).toFloat())
            "click" -> {
                if (d.has("nx") && d.has("ny")) setCursor(d.optDouble("nx").toFloat(), d.optDouble("ny").toFloat())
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
                if (t.isNotEmpty()) svc()?.typeText(t)
            }
            "key" -> key(d.optString("key", ""), mods(d), d.optInt("count", 1).coerceIn(1, 50))
            "touch" -> touch(d.optJSONArray("pts") ?: JSONArray())
            "global" -> globalByName(d.optString("what"))
        }
    }
}
