package com.localdrop.tv

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Flight Recorder / "Black Box" diagnostic telemetry engine for LocalDrop TV Studio.
 *
 * Captures everything needed to diagnose bugs (DeX freezes, popup windows, input locks,
 * RootDaemon failures, MediaProjection revocations, and uncaught crashes) across restarts
 * and reboots with minimal runtime overhead:
 *  - Thread-safe 500-event in-memory ring buffer + lock-free atomic event counters
 *  - Persistent rotating log files inside app private storage (blackbox_current.log / blackbox_prev.log)
 *  - Uncaught exception handler that flushes crash stack trace + recent events before death
 *  - Automatic Activity lifecycle + window display/size tracker via Application.ActivityLifecycleCallbacks
 *  - Live system self-audit ("what works, what failed, and what needs improvement on this ROM")
 */
object BlackBox {
    private const val TAG = "LocalDropBB"
    private const val MAX_RING = 500
    private const val MAX_CMD_RING = 350
    private const val MAX_WEB_RING = 120
    private const val MAX_FILE_BYTES = 384L * 1024L

    data class CmdTrace(
        val id: Long,
        val tsMs: Long,
        val startedNs: Long,
        val transport: String,
        val clientIp: String,
        val action: String,
        var payload: String,
        var clientCid: Long = 0L,
        var display: String = "",
        var mappedXY: String = "",
        var backend: String = "",
        var status: String = "queued",
        var reason: String = "",
        var reply: String = "",
        var repeatCount: Int = 1,
        var elapsedMs: Long = 0L,
        var writtenToDisk: Boolean = false,
    ) {
        fun formatLine(): String {
            val tm = formatTime(tsMs)
            val rep = if (repeatCount > 1) " (x$repeatCount)" else ""
            val dsp = if (display.isEmpty()) "?" else display
            val xy = if (mappedXY.isEmpty()) "" else " $mappedXY"
            val bk = if (backend.isEmpty()) "?" else backend
            val ack = if (reply.isEmpty()) "" else " | reply=$reply"
            val rsn = if (reason.isEmpty()) "" else " | WHY: $reason"
            return "#$id [$tm] $transport($clientIp) -> $action$rep [$payload] => $dsp$xy via $bk | $status (${elapsedMs}ms)$ack$rsn"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("ts", tsMs)
            .put("time", formatTime(tsMs))
            .put("transport", transport)
            .put("client_ip", clientIp)
            .put("action", action)
            .put("payload", payload)
            .put("client_cid", clientCid)
            .put("display", display)
            .put("mapped_xy", mappedXY)
            .put("backend", backend)
            .put("status", status)
            .put("reason", reason)
            .put("reply", reply)
            .put("repeat", repeatCount)
            .put("elapsed_ms", elapsedMs)
    }

    data class Event(
        val tsMs: Long,
        val upMs: Long,
        val thread: String,
        val level: String,
        val tag: String,
        val msg: String,
        val meta: String,
    ) {
        fun formatLine(): String {
            val tm = formatTime(tsMs)
            val m = if (meta.isEmpty()) "" else " | $meta"
            return "[$tm +${upMs}ms $thread/$level/$tag] $msg$m"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("ts", tsMs)
            .put("time", formatTime(tsMs))
            .put("uptime_ms", upMs)
            .put("thread", thread)
            .put("level", level)
            .put("tag", tag)
            .put("msg", msg)
            .put("meta", meta)
    }

    @Volatile private var initialized = false
    @Volatile private var appCtx: Context? = null
    private val startElapsed = SystemClock.elapsedRealtime()
    private val ringLock = Any()
    private val ring = ArrayDeque<Event>(MAX_RING + 4)
    private val cmdSeq = AtomicLong(0L)
    private val cmdLock = Any()
    private val cmdRing = ArrayDeque<CmdTrace>(MAX_CMD_RING + 4)
    private val cmdById = LinkedHashMap<Long, CmdTrace>(MAX_CMD_RING + 16)
    private val webLock = Any()
    private val webRing = ArrayDeque<String>(MAX_WEB_RING + 4)
    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private val openActivities = ConcurrentHashMap<Int, String>()
    private val ioLock = Any()
    private val ioExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "blackbox-io").apply { isDaemon = true }
    }

    private var curFile: File? = null
    private var prevFile: File? = null
    private var crashFile: File? = null

    private val timeFmtLock = Any()
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun formatTime(ms: Long): String = synchronized(timeFmtLock) { timeFmt.format(Date(ms)) }

    private fun formatMeta(kv: Array<out Pair<String, Any?>>): String {
        if (kv.isEmpty()) return ""
        val sb = StringBuilder()
        for ((i, p) in kv.withIndex()) {
            if (i > 0) sb.append(", ")
            sb.append(p.first).append('=').append(p.second?.toString()?.replace('\n', ' ')?.take(220) ?: "null")
        }
        return sb.toString()
    }

    @Synchronized
    fun init(ctx: Context) {
        val c = ctx.applicationContext ?: ctx
        appCtx = c
        if (initialized) return
        initialized = true

        try {
            val dir = File(c.filesDir, "blackbox").apply { mkdirs() }
            val cf = File(dir, "blackbox_current.log")
            val pf = File(dir, "blackbox_prev.log")
            crashFile = File(dir, "blackbox_crash_last.txt")
            if (cf.isFile && cf.length() > 16 * 1024L) {
                try {
                    if (pf.exists()) pf.delete()
                    cf.renameTo(pf)
                } catch (_: Exception) {
                }
            }
            curFile = cf
            prevFile = pf
        } catch (_: Exception) {
        }

        installCrashHandler()
        registerActivityTracker(c)

        record(
            "STATE",
            "BOOT",
            "BlackBox initialized",
            "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "ver" to Cfg.VERSION,
            "pid" to Process.myPid(),
            "displays" to describeAllDisplays(c),
        )
    }

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashSync(thread, throwable)
                appCtx?.let { SelfHeal.onUncaughtCrash(it, throwable) }
            } catch (_: Throwable) {
            }
            if (Cfg.serverEnabled && Cfg.watchdogEnabled && Cfg.autoForceRestart) {
                android.os.Process.killProcess(android.os.Process.myPid())
                Runtime.getRuntime().halt(2)
            } else {
                prev?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun writeCrashSync(t: Thread, err: Throwable) {
        val sw = StringWriter()
        err.printStackTrace(PrintWriter(sw))
        val trace = sw.toString()
        val ev = Event(
            System.currentTimeMillis(),
            SystemClock.elapsedRealtime() - startElapsed,
            t.name,
            "CRASH",
            "UNCAUGHT",
            err.toString().take(300),
            "pid=${Process.myPid()}",
        )
        synchronized(ringLock) {
            if (ring.size >= MAX_RING) ring.removeFirst()
            ring.addLast(ev)
        }
        Log.e(TAG, ev.formatLine(), err)
        synchronized(ioLock) {
            val c = appCtx
            val body = buildString {
                append("=== UNCAUGHT CRASH REPORT ===\n")
                append("Time: ").append(formatTime(ev.tsMs)).append('\n')
                append("Thread: ").append(t.name).append(" (id=").append(t.id).append(")\n")
                append("Exception:\n").append(trace).append('\n')
                if (c != null) {
                    append("\n--- Diagnostics at crash ---\n")
                    for (line in buildDiagnostics(c)) append(line).append('\n')
                }
                append("\n--- Last Events ---\n")
                for (e in snapshotEvents()) append(e.formatLine()).append('\n')
            }
            try {
                crashFile?.writeText(body, Charsets.UTF_8)
            } catch (_: Throwable) {
            }
            appendLineSync(ev.formatLine() + "\n" + trace)
        }
    }

    private fun registerActivityTracker(c: Context) {
        val app = c as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(act: Activity, savedInstanceState: Bundle?) {
                val did = Util.currentDisplayId(act)
                openActivities[System.identityHashCode(act)] = "${act.javaClass.simpleName}@D$did"
                record("I", "WIN_LIFE", "${act.javaClass.simpleName} created", "display" to did, "task" to act.taskId)
            }

            override fun onActivityStarted(act: Activity) {}

            override fun onActivityResumed(act: Activity) {
                val did = Util.currentDisplayId(act)
                act.window?.decorView?.post {
                    val v = act.window?.decorView
                    val sz = if (v != null) "${v.width}x${v.height}" else "?"
                    openActivities[System.identityHashCode(act)] = "${act.javaClass.simpleName}@D$did($sz)"
                    record("I", "WIN_LIFE", "${act.javaClass.simpleName} resumed", "display" to did, "winSize" to sz)
                }
            }

            override fun onActivityPaused(act: Activity) {}
            override fun onActivityStopped(act: Activity) {}
            override fun onActivitySaveInstanceState(act: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(act: Activity) {
                openActivities.remove(System.identityHashCode(act))
                record("I", "WIN_LIFE", "${act.javaClass.simpleName} destroyed", "display" to Util.currentDisplayId(act))
            }
        })
    }

    fun bump(metric: String, delta: Long = 1L) {
        counters.computeIfAbsent(metric) { AtomicLong(0L) }.addAndGet(delta)
    }

    fun record(level: String, tag: String, msg: String, vararg kv: Pair<String, Any?>) {
        val ev = Event(
            tsMs = System.currentTimeMillis(),
            upMs = SystemClock.elapsedRealtime() - startElapsed,
            thread = Thread.currentThread().name,
            level = level,
            tag = tag,
            msg = msg,
            meta = formatMeta(kv),
        )
        synchronized(ringLock) {
            if (ring.size >= MAX_RING) ring.removeFirst()
            ring.addLast(ev)
        }
        val line = ev.formatLine()
        when (level) {
            "E", "CRASH" -> Log.e(TAG, line)
            "W" -> Log.w(TAG, line)
            "STATE", "I" -> Log.i(TAG, line)
            else -> Log.d(TAG, line)
        }
        ioExec.execute {
            try {
                appendLineSync(line)
            } catch (_: Throwable) {
            }
        }
    }

    private fun appendLineSync(line: String) {
        val cf = curFile ?: return
        synchronized(ioLock) {
            try {
                if (cf.isFile && cf.length() >= MAX_FILE_BYTES) {
                    val pf = prevFile
                    if (pf != null) {
                        if (pf.exists()) pf.delete()
                        cf.renameTo(pf)
                    }
                }
                BufferedWriter(OutputStreamWriter(FileOutputStream(cf, true), Charsets.UTF_8)).use { w ->
                    w.write(line)
                    w.newLine()
                    w.flush()
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun snapshotEvents(): List<Event> = synchronized(ringLock) { ArrayList(ring) }

    fun snapshotCmdTraces(): List<CmdTrace> = synchronized(cmdLock) { ArrayList(cmdRing) }

    fun snapshotWebEvents(): List<String> = synchronized(webLock) { ArrayList(webRing) }

    fun summarizeCommand(d: JSONObject): String {
        val sb = StringBuilder()
        fun add(k: String, v: String) {
            if (v.isEmpty()) return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(k).append('=').append(v.take(60))
        }
        if (d.has("type")) add("type", d.optString("type"))
        if (d.has("phase")) add("phase", d.optString("phase"))
        if (d.has("button")) add("btn", d.optString("button"))
        if (d.optBoolean("double", false)) add("dbl", "1")
        if (d.has("nx") && d.has("ny")) add("n", "${d.optString("nx")},${d.optString("ny")}")
        else if (d.has("x") && d.has("y")) add("xy", "${d.optString("x")},${d.optString("y")}")
        if (d.has("ctrl_w") && d.has("ctrl_h")) add("ctrl", "${d.optString("ctrl_w")}x${d.optString("ctrl_h")}")
        if (d.has("dx") || d.has("dy")) add("dxy", "${d.optString("dx", "0")},${d.optString("dy", "0")}")
        if (d.has("pts")) add("pts", d.optJSONArray("pts")?.length()?.toString() ?: "0")
        if (d.has("key")) add("key", d.optString("key"))
        if (d.has("dir")) add("dir", d.optString("dir"))
        if (d.has("mods")) add("mods", d.optJSONArray("mods")?.toString() ?: "")
        if (d.has("package") || d.has("target")) add("app", d.optString("package", d.optString("target")))
        if (d.has("mode")) add("mode", d.optString("mode"))
        if (d.has("text")) add("len", d.optString("text").length.toString())
        if (d.has("cmd")) add("cmd", d.optString("cmd"))
        if (d.has("title")) add("title", d.optString("title"))
        return sb.toString()
    }

    fun beginTrace(
        transport: String,
        clientIp: String,
        action: String,
        payload: String,
        clientCid: Long = 0L,
    ): Long {
        val nowMs = System.currentTimeMillis()
        val nowNs = System.nanoTime()
        val act = action.ifEmpty { "?" }
        val deep = try { Cfg.deepTrace } catch (_: Throwable) { false }
        synchronized(cmdLock) {
            // Coalesce consecutive move/move_abs packets when deepTrace is OFF so clicks/errors stay visible for minutes
            if (!deep && (act == "move" || act == "move_abs") && cmdRing.isNotEmpty()) {
                val last = cmdRing.last
                if (last.action == act && last.transport == transport && (last.status == "queued" || last.status == "dispatched" || last.status == "ok")) {
                    last.repeatCount++
                    last.payload = payload
                    last.reply = ""
                    return last.id
                }
            }
            val id = cmdSeq.incrementAndGet()
            val tr = CmdTrace(
                id = id,
                tsMs = nowMs,
                startedNs = nowNs,
                transport = transport,
                clientIp = clientIp,
                action = act,
                payload = payload,
                clientCid = clientCid,
            )
            if (cmdRing.size >= MAX_CMD_RING) {
                val old = cmdRing.removeFirst()
                cmdById.remove(old.id)
            }
            cmdRing.addLast(tr)
            cmdById[id] = tr
            return id
        }
    }

    fun updateTraceRouting(
        tid: Long,
        display: String,
        mappedXY: String,
        backend: String,
        status: String = "dispatched",
        reason: String = "",
    ) {
        if (tid <= 0L) return
        synchronized(cmdLock) {
            val tr = cmdById[tid] ?: return
            if (display.isNotEmpty()) tr.display = display
            if (mappedXY.isNotEmpty()) tr.mappedXY = mappedXY
            if (backend.isNotEmpty()) tr.backend = backend
            tr.status = status
            if (reason.isNotEmpty()) tr.reason = reason
            tr.elapsedMs = ((System.nanoTime() - tr.startedNs) / 1_000_000L).coerceAtLeast(0L)
        }
    }

    fun setTraceAck(tid: Long, reply: String) {
        if (tid <= 0L) return
        synchronized(cmdLock) {
            val tr = cmdById[tid] ?: return
            tr.reply = reply.take(180)
        }
    }

    fun finishTrace(
        tid: Long,
        status: String,
        reason: String,
        backend: String = "",
        reply: String = "",
    ): CmdTrace? {
        if (tid <= 0L) return null
        val snap: CmdTrace
        val shouldPersist: Boolean
        synchronized(cmdLock) {
            val tr = cmdById[tid] ?: return null
            if (backend.isNotEmpty()) tr.backend = backend
            tr.status = status
            if (reason.isNotEmpty()) tr.reason = reason
            if (reply.isNotEmpty()) tr.reply = reply.take(180)
            tr.elapsedMs = ((System.nanoTime() - tr.startedNs) / 1_000_000L).coerceAtLeast(0L)
            val deep = try { Cfg.deepTrace } catch (_: Throwable) { false }
            val isMove = tr.action == "move" || tr.action == "move_abs"
            shouldPersist = !tr.writtenToDisk && (!isMove || status != "ok" || deep)
            if (shouldPersist) tr.writtenToDisk = true
            snap = tr.copy()
        }
        if (shouldPersist) {
            val lvl = if (status == "failed" || status == "rejected" || status == "cancelled" || status == "dropped") "W" else "D"
            record(
                lvl,
                "CMD",
                snap.formatLine(),
            )
        }
        return snap
    }

    fun recordWebClientBatch(arr: JSONArray?) {
        if (arr == null) return
        val added = ArrayList<String>()
        synchronized(webLock) {
            for (i in 0 until minOf(arr.length(), 100)) {
                val obj = arr.optJSONObject(i)
                val line = if (obj != null) {
                    val t = obj.optString("t", "?")
                    val kind = obj.optString("kind", "ev")
                    val mode = obj.optString("mode", "")
                    val tr = obj.optString("tr", "")
                    val act = obj.optString("act", "")
                    val rect = obj.optString("rect", "")
                    val info = obj.optString("info", "")
                    "[$t web/$kind $tr mode=$mode rect=$rect] $act $info".trim()
                } else {
                    arr.optString(i).take(300)
                }
                if (line.isBlank()) continue
                if (webRing.size >= MAX_WEB_RING) webRing.removeFirst()
                webRing.addLast(line)
                added.add(line)
            }
        }
        if (added.isNotEmpty()) {
            ioExec.execute {
                for (l in added) appendLineSync("[WEB_TRACE] $l")
            }
        }
    }

    fun snapshotCounters(): Map<String, Long> {
        val out = linkedMapOf<String, Long>()
        counters.entries.sortedBy { it.key }.forEach { out[it.key] = it.value.get() }
        return out
    }

    fun describeAllDisplays(ctx: Context): String {
        return try {
            val dm = ctx.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val parts = ArrayList<String>()
            for (d in dm.displays) {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                d.getRealMetrics(m)
                val ls = Util.displayLayerStack(d)
                parts.add("D${d.displayId}[${d.name ?: "?"}, ${m.widthPixels}x${m.heightPixels}@${m.densityDpi}, ls=$ls, st=${d.state}, valid=${d.isValid}, flags=0x${Integer.toHexString(d.flags)}]")
            }
            parts.joinToString("; ")
        } catch (e: Exception) {
            "err=${e.message}"
        }
    }

    fun buildDiagnostics(ctx: Context): List<String> {
        val c = ctx.applicationContext ?: ctx
        val out = ArrayList<String>()
        val st = DisplayController.state
        val httpRunning = ServerService.http?.running == true
        val overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c)
        val batteryOk = if (Build.VERSION.SDK_INT >= 23) {
            try { (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName) } catch (_: Exception) { false }
        } else true
        val storageOk = if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else if (Build.VERSION.SDK_INT >= 23) {
            c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        } else true
        val deskMode = (c.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK
        val ext = Util.externalDisplay(c)

        // 1. Server & Watchdog Health
        if (!Cfg.serverEnabled) {
            out += "[WARN] Studio Server is disabled in settings (serverEnabled=false)."
        } else if (!httpRunning) {
            out += "[ISSUE] Studio Server is enabled yet HttpServer is NOT running (serviceAlive=${ServerService.serviceAlive})."
        } else {
            out += "[OK] Studio Server HTTP+WS active on ${Util.ip()}:${Cfg.activePort} (configured ${Cfg.port}), clients=${ServerService.wsClientsCount}."
        }
        if (!batteryOk) {
            out += "[DEV/WARN] Battery optimization NOT ignored — Samsung One UI may sleep/kill ServerService & WatchdogReceiver in background."
        }

        // 2. Display & DeX Routing Health
        out += "[INFO] DisplayController: mode=${st.mode}, ActiveDisplay=D${st.displayId} (${st.width}x${st.height} @${st.dpi}dpi, ls=${st.layerStack}), controlMode=${Cfg.controlMode}, uiModeDesk=$deskMode."
        if (Cfg.controlMode == Cfg.MODE_DEX && ext == null) {
            out += "[WARN] ControlMode is Force DeX, but no valid external DeX display is detected -> fell back to Phone D0."
        }
        if (ext != null && st.displayId == Display.DEFAULT_DISPLAY && Cfg.controlMode == Cfg.MODE_AUTO) {
            out += "[ISSUE] External display D${ext.id} exists, yet ActiveDisplay stayed at D0!"
        }

        // 3. Privileged Engine (Root uid=0 OR ADB uid=2000) & Capture Pipeline
        if (RootBridge.alive) {
            out += "[OK] Companion alive via ${RootBridge.privMode} (uid=${RootBridge.uid}, setDisplayId=${RootBridge.supportsDisplayId}, SurfaceControl=${RootBridge.supportsSurfaceControl}, capPort=${RootBridge.capPort})."
            if (ext != null && !RootBridge.supportsDisplayId) {
                out += "[ISSUE/DEV] ROM lacks InputEvent.setDisplayId(int); DeX D${ext.id} direct injection cannot route without Accessibility/touchpad."
            }
            if (RootBridge.rootCaptureFailed) {
                out += "[WARN/DEV] Companion SurfaceControl capture failed (${RootBridge.lastError}); use MediaProjection on D${st.displayId}."
            }
        } else {
            val rooted = RootBridge.hasSuBinary()
            if (rooted && Cfg.useRoot) {
                out += "[ISSUE] Root binary detected but RootDaemon is NOT alive (${RootBridge.lastError.ifEmpty { "denied/timeout" }})."
            } else {
                out += "[INFO] Non-rooted device (no su) | ADB TCP(${Cfg.adbHost}:${Cfg.adbPort}) connected=${AdbBridge.connected} (${AdbBridge.lastError.ifEmpty { "idle" }})."
            }
        }
        if (Cfg.healCount > 0 || Cfg.lastHealReason.isNotEmpty()) {
            out += "[INFO] SelfHeal: count=${Cfg.healCount}, autoForceRestart=${Cfg.autoForceRestart}, lastReason='${Cfg.lastHealReason}', httpFailStreak=${SelfHeal.httpFailStreak}."
        }

        if (!Screen.running) {
            out += "[WARN] Screen capture is STOPPED (mode=${Screen.mode}, revoked=${Screen.revoked}, lastErr='${Screen.lastError}')."
        } else if (Screen.captureDisplayId != st.displayId) {
            out += "[ISSUE/DEV] Capture Display mismatch: Screen.captureDisplayId=D${Screen.captureDisplayId} vs ActiveDisplay=D${st.displayId}!"
        } else {
            out += "[OK] Screen streaming healthy on D${Screen.captureDisplayId} via ${Screen.mode} (${Screen.realW}x${Screen.realH})."
        }

        // 4. Accessibility & Input Injection
        if (!RootBridge.alive && InputService.inst == null) {
            out += "[CRITICAL] BOTH RootDaemon AND AccessibilityService are OFF! Touch, Click, Key, & D-Pad cannot reach Android until Accessibility is enabled in Settings or Root (su) is granted."
        }
        if (Cfg.dexPadMode && InputService.inst == null) {
            out += "[ISSUE] DeX Touchpad Mode (dexPad=true) is ON, yet AccessibilityService is OFF — all mouse moves & clicks are dropped!"
        }
        if (InputService.inst == null) {
            out += "[WARN] AccessibilityService (InputService) is NOT active — Phone D0 direct gestures, Pad relay, & D-Pad focus fallback are disabled."
        } else {
            out += "[OK] InputService active (gestures=${InputService.gestures}, liveBroken=${InputService.inst?.live?.broken}, err='${InputService.lastError}')."
        }
        if (Input.lastInjectionError.isNotEmpty() || Cfg.lastError.isNotEmpty()) {
            out += "[WARN] Recent errors: input='${Input.lastInjectionError}' | cfg='${Cfg.lastError}' | screen='${Screen.lastError}' | root='${RootBridge.lastError}'."
        }
        val wdRoot = counters["root.watchdog_cancel"]?.get() ?: 0L
        val injFail = counters["root.inject_fail"]?.get() ?: 0L
        val accLiveWd = counters["acc.live_watchdog"]?.get() ?: 0L
        val accPadWd = counters["acc.pad_watchdog"]?.get() ?: 0L
        if (wdRoot > 0 || injFail > 0 || accLiveWd > 0 || accPadWd > 0) {
            out += "[DEV/ALERT] Pointer safety triggers fired: rootWatchdogCancel=$wdRoot, rootInjectFail=$injFail, accLiveWatchdog=$accLiveWd, accPadWatchdog=$accPadWd."
        }

        // 5. Overlays, Storage & Memory
        if (!overlayOk) out += "[INFO] SYSTEM_ALERT_WINDOW is OFF (optional Studio Lower Third will render inside Stage Activity only)."
        if (!storageOk) out += "[WARN] Storage permission missing — Kiosk folder scan & BlackBox download export restricted."
        val crash = crashFile
        if (crash != null && crash.isFile && crash.length() > 0L) {
            out += "[CRASH_RECORDED] Uncaught crash trace recorded at ${formatTime(crash.lastModified())} — see Crash section below!"
        }

        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val maxMb = rt.maxMemory() / (1024 * 1024)
        val folderCnt = try { StudioDb.listFolders().size } catch (_: Exception) { -1 }
        val itemCnt = try { StudioDb.playlistJson().length() } catch (_: Exception) { -1 }
        out += "[INFO] OpenActivities=${openActivities.values} | Memory=${usedMb}MB/${maxMb}MB | StudioDb: folders=$folderCnt, playlist=$itemCnt, kioskState=${StudioDb.getConfig("kiosk_state", "?")}"
        return out
    }

    fun buildReportText(ctx: Context): String {
        val c = ctx.applicationContext ?: ctx
        val secPatch = if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else "pre-23"
        return buildString {
            append("============================================================\n")
            append("   LOCALDROP TV STUDIO — BLACK BOX DIAGNOSTIC REPORT\n")
            append("============================================================\n")
            append("Generated: ").append(formatTime(System.currentTimeMillis())).append('\n')
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n")
            append("OS: Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT)
                .append(", Patch ").append(secPatch).append(")\n")
            append("App Version: ").append(Cfg.VERSION).append(" | PID: ").append(Process.myPid()).append('\n')
            append("Uptime: ").append((SystemClock.elapsedRealtime() - startElapsed) / 1000L).append("s\n")
            append("Network: IPs=").append(Util.ips()).append(" | SSID=").append(Util.ssid(c))
                .append(" | Port=").append(Cfg.activePort).append('\n')
            append("Settings: controlMode=").append(Cfg.controlMode)
                .append(", defaultInput=").append(Cfg.defaultInputMode)
                .append(", quality=").append(Cfg.qualityName())
                .append(", useRoot=").append(Cfg.useRoot)
                .append(", dexPad=").append(Cfg.dexPadMode)
                .append(", keepScreenOn=").append(Cfg.keepScreenOn)
                .append(", watchdog=").append(Cfg.watchdogEnabled)
                .append(", showQrOnLaunch=").append(Cfg.showQrOnLaunch).append('\n')
            append("Displays Raw: ").append(describeAllDisplays(c)).append('\n')

            append("\n--- [1] SYSTEM HEALTH & DEV FINDINGS ---\n")
            for (d in buildDiagnostics(c)) append(d).append('\n')

            append("\n--- [2] EVENT COUNTERS ---\n")
            val cnts = snapshotCounters()
            if (cnts.isEmpty()) append("(none yet)\n")
            else for ((k, v) in cnts) append("  ").append(k).append(" = ").append(v).append('\n')

            val crash = crashFile
            if (crash != null && crash.isFile && crash.length() > 0L) {
                append("\n--- [3] LAST UNCAUGHT CRASH ---\n")
                try {
                    append(crash.readText(Charsets.UTF_8).take(12_000)).append('\n')
                } catch (_: Exception) {
                }
            }

            val evs = snapshotEvents()
            append("\n--- [4] RECENT IN-MEMORY TIMELINE (").append(evs.size).append(" events) ---\n")
            for (e in evs) append(e.formatLine()).append('\n')

            val cmds = snapshotCmdTraces()
            append("\n--- [5] WEB COMMANDS & OS RESPONSES TRACE (").append(cmds.size).append(" entries, deepTrace=").append(Cfg.deepTrace).append(") ---\n")
            if (cmds.isEmpty()) append("(no web control commands recorded yet)\n")
            else for (c in cmds) append(c.formatLine()).append('\n')

            val webs = snapshotWebEvents()
            if (webs.isNotEmpty()) {
                append("\n--- [6] BROWSER-SIDE TELEMETRY (localdrop.html, ").append(webs.size).append(" entries) ---\n")
                for (w in webs) append(w).append('\n')
            }

            val pf = prevFile
            if (pf != null && pf.isFile && pf.length() > 0L) {
                append("\n--- [7] PREVIOUS SESSION LOG TAIL (up to 8KB) ---\n")
                try {
                    val txt = pf.readText(Charsets.UTF_8)
                    append(if (txt.length > 8192) txt.substring(txt.length - 8192) else txt).append('\n')
                } catch (_: Exception) {
                }
            }
        }
    }

    fun snapshotJson(ctx: Context): JSONObject {
        val c = ctx.applicationContext ?: ctx
        val diagArr = JSONArray()
        for (d in buildDiagnostics(c)) diagArr.put(d)
        val cntObj = JSONObject()
        for ((k, v) in snapshotCounters()) cntObj.put(k, v)
        val evArr = JSONArray()
        for (e in snapshotEvents()) evArr.put(e.toJson())
        val cmdArr = JSONArray()
        for (tr in snapshotCmdTraces()) cmdArr.put(tr.toJson())
        val webArr = JSONArray()
        for (w in snapshotWebEvents()) webArr.put(w)
        return JSONObject()
            .put("generated_ms", System.currentTimeMillis())
            .put("ver", Cfg.VERSION)
            .put("deep_trace", Cfg.deepTrace)
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .put("displays", describeAllDisplays(c))
            .put("diagnostics", diagArr)
            .put("counters", cntObj)
            .put("events", evArr)
            .put("cmd_trace", cmdArr)
            .put("web_trace", webArr)
            .put("has_crash", crashFile?.let { it.isFile && it.length() > 0L } == true)
            .put("report_text", buildReportText(c))
    }

    fun exportToDownloads(ctx: Context): File? {
        return try {
            Store.init(ctx)
            val stamp = synchronized(timeFmtLock) { fileFmt.format(Date()) }
            val dst = File(Store.folder, "LocalDrop_BlackBox_$stamp.txt")
            dst.writeText(buildReportText(ctx), Charsets.UTF_8)
            record("I", "BLACKBOX", "Exported BlackBox report", "path" to dst.absolutePath, "bytes" to dst.length())
            dst
        } catch (e: Exception) {
            record("E", "BLACKBOX", "Export failed", "err" to e.message)
            null
        }
    }

    fun clear() {
        synchronized(ringLock) { ring.clear() }
        synchronized(cmdLock) {
            cmdRing.clear()
            cmdById.clear()
        }
        synchronized(webLock) { webRing.clear() }
        counters.clear()
        synchronized(ioLock) {
            try { curFile?.writeText("", Charsets.UTF_8) } catch (_: Exception) {}
            try { prevFile?.delete() } catch (_: Exception) {}
            try { crashFile?.delete() } catch (_: Exception) {}
        }
        record("STATE", "BLACKBOX", "Logs cleared manually")
    }
}
