package com.localdrop.tv

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Host-side bridge to RootDaemon running via `su` + `app_process`.
 * Keeps one persistent root process alive for low-latency InputManager injection
 * with Display ID + SurfaceControl multi-display screen capture on Android 8/9.
 */
object RootBridge {
    @Volatile var alive = false
        private set
    @Volatile var uid = -1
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
    private var writer: BufferedWriter? = null
    private val sendLock = Any()
    private val startLock = Any()

    @Volatile var onCaptureReady: ((Int) -> Unit)? = null
    @Volatile var onCaptureError: ((String) -> Unit)? = null
    @Volatile var onInjectionError: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun startIfNeeded(forceRetry: Boolean = false): Boolean {
        val c = appCtx ?: return false
        if (!Cfg.useRoot) return false
        if (alive && procAlive()) return true
        synchronized(startLock) {
            if (alive && procAlive()) return true
            if (forceRetry) rootCaptureFailed = false
            if (tried && !forceRetry && (lastError.contains("denied", true) || lastError.contains("timeout", true))) return false
            tried = true
            return launch(c)
        }
    }

    private fun procAlive(): Boolean {
        val p = proc ?: return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun launch(c: Context): Boolean {
        stop()
        val apk = try {
            c.packageCodePath
        } catch (e: Exception) {
            lastError = "apk_path_err: ${e.message}"
            return false
        }
        val cmdLine = "CLASSPATH='$apk' app_process /system/bin --nice-name=localdrop-root com.localdrop.tv.RootDaemon"
        val p = try {
            ProcessBuilder("su", "-c", cmdLine).redirectErrorStream(false).start()
        } catch (e: Exception) {
            lastError = "su launch failed: ${e.message ?: "not_rooted"}"
            Cfg.lastError = lastError
            return false
        }
        proc = p
        val w = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
        writer = w
        val readyLatch = CountDownLatch(1)

        thread(isDaemon = true, name = "root-stdout") {
            try {
                val br = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val d = JSONObject(line)
                        when (d.optString("type")) {
                            "ready" -> {
                                uid = d.optInt("uid", -1)
                                alive = d.optBoolean("ready", false) && uid == 0
                                supportsDisplayId = d.optBoolean("setDisplayId", false)
                                supportsSurfaceControl = d.optBoolean("surfaceControl", false)
                                capPort = d.optInt("capPort", 0)
                                val err = d.optString("err", "")
                                if (!alive) {
                                    lastError = if (err.isNotEmpty()) err else "uid=$uid (root denied)"
                                    Cfg.lastError = lastError
                                    BlackBox.record("E", "ROOT", "RootDaemon denied/failed ready", "uid" to uid, "err" to lastError)
                                } else {
                                    lastError = err
                                    BlackBox.record("STATE", "ROOT", "RootDaemon ready", "uid" to uid, "setDisplayId" to supportsDisplayId, "surfaceControl" to supportsSurfaceControl, "capPort" to capPort, "err" to err)
                                    val cp = capPort
                                    if (cp > 0 && !rootCaptureFailed) onCaptureReady?.invoke(cp)
                                }
                                readyLatch.countDown()
                            }
                            "cap_ok" -> {
                                // Only clear failure state; NEVER re-invoke onCaptureReady (would tear down active socket!)
                                rootCaptureFailed = false
                                BlackBox.record("STATE", "ROOT_CAP", "SurfaceControl capture ok", "display" to d.optInt("display"), "rw" to d.optInt("rw"), "rh" to d.optInt("rh"), "ls" to d.optInt("layerStack"))
                            }
                            "cap_err" -> {
                                rootCaptureFailed = true
                                val err = d.optString("err", "surface_control_failed")
                                lastError = "Root capture: $err"
                                Cfg.lastError = lastError
                                BlackBox.record("E", "ROOT_CAP", "SurfaceControl failed", "err" to err)
                                onCaptureError?.invoke(err)
                            }
                            "pointer_wd" -> {
                                BlackBox.bump("root.watchdog_cancel")
                                BlackBox.record("W", "ROOT_WD", "RootDaemon auto-cancelled stuck pointer", "touch" to d.optBoolean("touch"), "mouse" to d.optBoolean("mouse"))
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
                                    lastError = "Root inject: $err"
                                    Cfg.lastError = lastError
                                    BlackBox.bump("root.inject_fail")
                                    BlackBox.record("W", "ROOT_INJ", "Injection failed", "cmd" to "$cmd/$sub", "did" to did, "err" to err)
                                    onInjectionError?.invoke(lastError)
                                }
                                if (tid > 0L) {
                                    val msg = if (ok) {
                                        "RootDaemon InputManager($cmd/$sub, D$did @$ix,$iy, dev=-1, ${us}us) -> true"
                                    } else {
                                        "RootDaemon InputManager($cmd/$sub, D$did @$ix,$iy, ${us}us) REJECTED -> $err"
                                    }
                                    BlackBox.finishTrace(tid, if (ok) "ok" else "failed", msg)
                                }
                            }
                            else -> {
                                if (d.has("ok") && !d.optBoolean("ok", true)) {
                                    val err = d.optString("err", "inject_failed")
                                    lastError = "Root inject: $err"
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
            } catch (_: Exception) {
            } finally {
                alive = false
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
                        Cfg.lastError = lastError
                    }
                }
                if (!alive && sb.isNotEmpty() && lastError.isEmpty()) {
                    lastError = sb.toString().trim()
                    Cfg.lastError = lastError
                }
            } catch (_: Exception) {
            }
        }

        readyLatch.await(3500, TimeUnit.MILLISECONDS)
        if (!alive && lastError.isEmpty()) {
            lastError = "su daemon did not respond (denied or timeout)"
            Cfg.lastError = lastError
        }
        return alive
    }

    fun stop() {
        alive = false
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
        try { proc?.destroy() } catch (_: Exception) {}
        proc = null
    }

    private fun send(obj: JSONObject): Boolean {
        if (!alive || !procAlive()) {
            alive = false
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
                lastError = "Root pipe write failed: ${e.message}"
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
