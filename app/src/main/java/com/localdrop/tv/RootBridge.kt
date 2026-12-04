package com.localdrop.tv

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Host-side bridge to RootDaemon running via EITHER:
 *  1) `su` + `app_process` (uid=0 Root), OR
 *  2) Internal ADB over TCP (`AdbBridge` -> `app_process`, uid=2000 shell) without Root!
 * Keeps one persistent privileged process alive for InputManager injection with
 * Display ID + SurfaceControl multi-display screen capture on Android 8/9.
 */
object RootBridge {
    @Volatile var alive = false
        private set
    @Volatile var uid = -1
        private set
    @Volatile var privMode = "none" // "root" | "adb" | "none"
        private set
    @Volatile var supportsDisplayId = false
        private set
    @Volatile var supportsSurfaceControl = false
        private set
    @Volatile var capPort = 0
        private set
    @Volatile var rootCaptureFailed = false
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var tried = false
        private set

    private var appCtx: Context? = null
    private var proc: Process? = null
    private var ctrlSocket: Socket? = null
    private var writer: BufferedWriter? = null
    private val sendLock = Any()
    private val startLock = Any()

    @Volatile var onCaptureReady: ((Int) -> Unit)? = null
    @Volatile var onCaptureError: ((String) -> Unit)? = null
    @Volatile var onInjectionError: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun hasSuBinary(): Boolean {
        val bins = listOf("/sbin/su", "/system/xbin/su", "/system/bin/su", "/vendor/bin/su", "/su/bin/su", "/data/adb/magisk")
        for (p in bins) {
            try {
                if (java.io.File(p).exists()) return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun startIfNeeded(forceRetry: Boolean = false): Boolean {
        val c = appCtx ?: return false
        if (alive && procAlive()) return true
        synchronized(startLock) {
            if (alive && procAlive()) return true
            if (forceRetry) rootCaptureFailed = false
            if (tried && !forceRetry && !AdbBridge.connected &&
                (lastError.contains("denied", true) || lastError.contains("timeout", true) || lastError.contains("unrooted", true))) {
                return false
            }
            tried = true
            // 1) Try su only when su binary is actually visible & enabled
            if (Cfg.useRoot && hasSuBinary()) {
                if (launchViaSu(c)) return true
            }
            // 2) Fallback / Non-Root path: internal ADB over TCP (uid=2000 shell)
            if (Cfg.adbAutoConnect || forceRetry) {
                if (launchViaAdb(c)) return true
            }
            if (!alive && !hasSuBinary() && lastError.isEmpty()) {
                lastError = "No su binary (non-rooted); enable Accessibility or ADB TCP"
            }
            return false
        }
    }

    fun startViaAdbNow(): Boolean {
        val c = appCtx ?: return false
        if (alive && procAlive() && privMode == "adb") return true
        synchronized(startLock) {
            rootCaptureFailed = false
            return launchViaAdb(c)
        }
    }

    private fun procAlive(): Boolean {
        ctrlSocket?.let { s ->
            return !s.isClosed && s.isConnected
        }
        val p = proc ?: return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun probeSuPaths(): String {
        val bins = listOf("/sbin/su", "/system/xbin/su", "/system/bin/su", "/vendor/bin/su", "/su/bin/su", "/data/adb/magisk")
        val found = ArrayList<String>()
        for (p in bins) {
            try {
                val f = java.io.File(p)
                if (f.exists()) found.add("$p(ex=${f.canExecute()},sz=${f.length()})")
            } catch (_: Exception) {
            }
        }
        return if (found.isEmpty()) "no_su_binary" else found.joinToString(",")
    }

    private fun handleLine(line: String, readyLatch: CountDownLatch, expectedToken: String, modeHint: String) {
        try {
            val d = JSONObject(line)
            when (d.optString("type")) {
                "auth" -> {
                    if (expectedToken.isNotEmpty() && d.optString("token") != expectedToken) {
                        lastError = "Companion token mismatch"
                        readyLatch.countDown()
                    }
                }
                "ready" -> {
                    uid = d.optInt("uid", -1)
                    val okReady = d.optBoolean("ready", false) && (uid == 0 || uid == 2000)
                    alive = okReady
                    privMode = if (!okReady) "none" else if (uid == 0) "root" else modeHint
                    supportsDisplayId = d.optBoolean("setDisplayId", false)
                    supportsSurfaceControl = d.optBoolean("surfaceControl", false)
                    capPort = d.optInt("capPort", 0)
                    val err = d.optString("err", "")
                    if (!alive) {
                        lastError = if (err.isNotEmpty()) err else "uid=$uid (privileged init denied)"
                        Cfg.lastError = lastError
                        BlackBox.record("E", "PRIV", "Companion denied/failed ready", "uid" to uid, "err" to lastError)
                    } else {
                        lastError = ""
                        BlackBox.record("STATE", "PRIV", "Privileged daemon ready", "mode" to privMode, "uid" to uid, "setDisplayId" to supportsDisplayId, "surfaceControl" to supportsSurfaceControl, "capPort" to capPort, "err" to err)
                        val cp = capPort
                        if (cp > 0 && !rootCaptureFailed) onCaptureReady?.invoke(cp)
                    }
                    readyLatch.countDown()
                }
                "cap_ok" -> {
                    rootCaptureFailed = false
                    BlackBox.record("STATE", "ROOT_CAP", "SurfaceControl capture ok", "display" to d.optInt("display"), "rw" to d.optInt("rw"), "rh" to d.optInt("rh"), "ls" to d.optInt("layerStack"))
                }
                "cap_err" -> {
                    rootCaptureFailed = true
                    val err = d.optString("err", "surface_control_failed")
                    lastError = "SurfaceControl capture: $err"
                    Cfg.lastError = lastError
                    BlackBox.record("E", "ROOT_CAP", "SurfaceControl failed", "err" to err)
                    onCaptureError?.invoke(err)
                }
                "pointer_wd" -> {
                    BlackBox.bump("root.watchdog_cancel")
                    BlackBox.record("W", "ROOT_WD", "Companion auto-cancelled stuck pointer", "touch" to d.optBoolean("touch"), "mouse" to d.optBoolean("mouse"))
                }
                "inj_ack" -> {
                    val tid = d.optLong("id", 0L)
                    val ok = d.optBoolean("ok", true)
                    val err = d.optString("err", "")
                    val cmd = d.optString("cmd", "?")
                    val sub = d.optString("sub", "")
                    val did = d.optInt("did", 0)
                    val ix = d.optInt("x", 0)
                    val iy = d.optInt("y", 0)
                    val us = d.optLong("us", 0L)
                    if (!ok) {
                        lastError = "Inject ($privMode): $err"
                        Cfg.lastError = lastError
                        BlackBox.bump("root.inject_fail")
                        BlackBox.record("W", "ROOT_INJ", "Injection failed", "cmd" to "$cmd/$sub", "did" to did, "err" to err)
                        onInjectionError?.invoke(lastError)
                    }
                    if (tid > 0L) {
                        val msg = if (ok) {
                            "Companion($privMode) InputManager($cmd/$sub, D$did @$ix,$iy, dev=-1, ${us}us) -> true"
                        } else {
                            "Companion($privMode) InputManager($cmd/$sub, D$did @$ix,$iy, ${us}us) REJECTED -> $err"
                        }
                        BlackBox.finishTrace(tid, if (ok) "ok" else "failed", msg)
                    }
                }
                else -> {
                    if (d.has("ok") && !d.optBoolean("ok", true)) {
                        val err = d.optString("err", "inject_failed")
                        lastError = "Inject ($privMode): $err"
                        Cfg.lastError = lastError
                        BlackBox.bump("root.inject_fail")
                        BlackBox.record("W", "ROOT_INJ", "Injection failed", "err" to err)
                        onInjectionError?.invoke(lastError)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun launchViaSu(c: Context): Boolean {
        stop()
        val apk = try {
            c.packageCodePath
        } catch (e: Exception) {
            lastError = "apk_path_err: ${e.message}"
            return false
        }
        val cmdLine = "CLASSPATH='$apk' app_process /system/bin --nice-name=localdrop-root com.localdrop.tv.RootDaemon"
        val candidates = listOf("su", "/sbin/su", "/system/xbin/su", "/system/bin/su", "/vendor/bin/su", "/su/bin/su")
        var p: Process? = null
        var launchErr = ""
        for (bin in candidates) {
            if (bin.startsWith("/") && !try { java.io.File(bin).exists() } catch (_: Exception) { false }) continue
            try {
                p = ProcessBuilder(bin, "-c", cmdLine).redirectErrorStream(false).start()
                BlackBox.record("I", "ROOT", "Started su process", "bin" to bin)
                break
            } catch (e: Exception) {
                launchErr = "$bin: ${e.message ?: "err"}"
            }
        }
        if (p == null) {
            val probe = probeSuPaths()
            lastError = "su launch failed ($launchErr) | probe=$probe"
            BlackBox.record("I", "ROOT", "su candidates unavailable", "err" to launchErr, "probe" to probe)
            return false
        }
        proc = p
        writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
        val readyLatch = CountDownLatch(1)

        thread(isDaemon = true, name = "root-stdout") {
            try {
                val br = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isNotBlank()) handleLine(line, readyLatch, "", "root")
                }
            } catch (_: Exception) {
            } finally {
                if (proc === p) {
                    alive = false
                    privMode = "none"
                }
                readyLatch.countDown()
            }
        }

        thread(isDaemon = true, name = "root-stderr") {
            try {
                val br = BufferedReader(InputStreamReader(p.errorStream, Charsets.UTF_8))
                val sb = StringBuilder()
                while (true) {
                    val l = br.readLine() ?: break
                    if (sb.length < 400) sb.append(l).append('\n')
                    if (l.contains("Permission denied", true) || l.contains("not allowed", true)) {
                        lastError = "su permission denied"
                    }
                }
                if (!alive && sb.isNotEmpty() && lastError.isEmpty()) {
                    lastError = sb.toString().trim()
                }
            } catch (_: Exception) {
            }
        }

        readyLatch.await(3500, TimeUnit.MILLISECONDS)
        if (!alive && lastError.isEmpty()) {
            lastError = "su daemon did not respond (denied or timeout)"
        }
        return alive
    }

    private fun launchViaAdb(c: Context): Boolean {
        stop()
        val apk = try {
            c.packageCodePath
        } catch (e: Exception) {
            lastError = "apk_path_err: ${e.message}"
            return false
        }
        if (!AdbBridge.connected) {
            val (ok, err) = AdbBridge.connect()
            if (!ok) {
                lastError = err
                return false
            }
        }
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val ss = try {
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 6000 }
        } catch (e: Exception) {
            lastError = "Ctrl socket bind failed: ${e.message}"
            return false
        }
        val ctrlPort = ss.localPort
        val readyLatch = CountDownLatch(1)

        thread(isDaemon = true, name = "adb-daemon-ctrl") {
            var s: Socket? = null
            try {
                s = ss.accept()
                try { ss.close() } catch (_: Exception) {}
                s.tcpNoDelay = true
                ctrlSocket = s
                writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                val br = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isNotBlank()) handleLine(line, readyLatch, token, "adb")
                }
            } catch (e: Exception) {
                if (!alive && lastError.isEmpty()) lastError = "ADB daemon connect failed: ${e.message}"
            } finally {
                try { ss.close() } catch (_: Exception) {}
                if (ctrlSocket === s) {
                    alive = false
                    privMode = "none"
                }
                readyLatch.countDown()
            }
        }

        val (spawned, spawnErr) = AdbBridge.spawnPrivilegedDaemon(apk, ctrlPort, token)
        if (!spawned) {
            try { ss.close() } catch (_: Exception) {}
            lastError = spawnErr
            return false
        }

        readyLatch.await(6000, TimeUnit.MILLISECONDS)
        if (!alive && lastError.isEmpty()) {
            lastError = "ADB daemon timed out waiting for loopback handshake"
        }
        return alive
    }

    fun stop() {
        alive = false
        privMode = "none"
        capPort = 0
        try {
            writer?.apply {
                write("{\"cmd\":\"quit\"}\n")
                flush()
                close()
            }
        } catch (_: Exception) {
        }
        writer = null
        try { ctrlSocket?.close() } catch (_: Exception) {}
        ctrlSocket = null
        try { proc?.destroy() } catch (_: Exception) {}
        proc = null
    }

    private fun send(obj: JSONObject): Boolean {
        if (!alive || !procAlive()) {
            alive = false
            privMode = "none"
            return false
        }
        val w = writer ?: return false
        return synchronized(sendLock) {
            try {
                w.write(obj.toString())
                w.write('\n'.code)
                w.flush()
                true
            } catch (e: Exception) {
                alive = false
                privMode = "none"
                lastError = "Companion pipe write failed: ${e.message}"
                Cfg.lastError = lastError
                false
            }
        }
    }

    fun sendTouch(phase: String, x: Float, y: Float, displayId: Int, tid: Long = 0L): Boolean {
        val obj = JSONObject()
            .put("cmd", "touch")
            .put("phase", phase)
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("display", displayId)
        if (tid > 0L) obj.put("id", tid)
        return send(obj)
    }

    fun sendMouse(type: String, x: Float, y: Float, displayId: Int, vscroll: Float = 0f, hscroll: Float = 0f, tid: Long = 0L): Boolean {
        val obj = JSONObject()
            .put("cmd", "mouse")
            .put("type", type)
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("display", displayId)
            .put("vscroll", vscroll.toDouble())
            .put("hscroll", hscroll.toDouble())
        if (tid > 0L) obj.put("id", tid)
        return send(obj)
    }

    fun sendKey(keyCode: Int, meta: Int, displayId: Int, tid: Long = 0L): Boolean {
        val obj = JSONObject()
            .put("cmd", "key")
            .put("code", keyCode)
            .put("meta", meta)
            .put("display", displayId)
        if (tid > 0L) obj.put("id", tid)
        return send(obj)
    }

    fun startCapture(displayId: Int, rw: Int, rh: Int, layerStack: Int, maxW: Int, fps: Int, jpegQ: Int): Boolean {
        return send(JSONObject()
            .put("cmd", "cap_start")
            .put("display", displayId)
            .put("rw", rw)
            .put("rh", rh)
            .put("ls", layerStack)
            .put("w", maxW)
            .put("fps", fps)
            .put("q", jpegQ))
    }

    fun stopCapture(): Boolean = send(JSONObject().put("cmd", "cap_stop"))

    fun cancelAll(): Boolean = send(JSONObject().put("cmd", "cancel"))
}
