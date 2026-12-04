package com.localdrop.tv

import android.content.Context
import android.os.Process
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Active Hard Self-Healing & Freeze/Crash Recovery Engine.
 * Probes three independent liveness signals every 5 seconds:
 *   1) Actual localhost HTTP GET /api/ping roundtrip (detects hung sockets / dead accept loop)
 *   2) Main Looper heartbeat (detects UI / Main thread ANR hangs > 14s)
 *   3) Input executor heartbeat (detects frozen input thread > 12s)
 *   4) Companion capture packet heartbeat (detects stalled SurfaceControl socket)
 * Escalates from soft recovery (rebind HTTP / restart companion) to forced process restart
 * backed by overlapping AlarmManager setExactAndAllowWhileIdle revivals.
 */
object SelfHeal {
    @Volatile private var running = false
    @Volatile private var appCtx: Context? = null
    private val restarting = AtomicBoolean(false)

    @Volatile var mainBeatAtMs = 0L
        private set
    @Volatile var inputBeatAtMs = 0L
        private set
    @Volatile var lastHttpOkAtMs = 0L
        private set
    @Volatile var httpFailStreak = 0
        private set

    private var mainPostedAtMs = 0L
    private var inputPostedAtMs = 0L
    private var loopThread: Thread? = null

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (running && loopThread?.isAlive == true) return
        running = true
        val now = System.currentTimeMillis()
        mainBeatAtMs = now
        inputBeatAtMs = now
        lastHttpOkAtMs = now
        mainPostedAtMs = now
        inputPostedAtMs = now
        httpFailStreak = 0

        loopThread = thread(isDaemon = true, name = "localdrop-hard-wd") {
            while (running) {
                try {
                    Thread.sleep(5000L)
                    if (!running) break
                    tick(ctx.applicationContext)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stop() {
        running = false
        try { loopThread?.interrupt() } catch (_: Exception) {}
        loopThread = null
    }

    private fun tick(ctx: Context) {
        if (!Cfg.serverEnabled || ServerService.intentionalStop || !Cfg.watchdogEnabled) return
        val now = System.currentTimeMillis()

        // 1) Main Looper hang check
        if (mainBeatAtMs < mainPostedAtMs && now - mainPostedAtMs > 15_000L) {
            BlackBox.bump("selfheal.main_hang")
            if (Cfg.autoForceRestart) {
                forceRestartProcess(ctx, "main_thread_freeze_${(now - mainPostedAtMs) / 1000}s", reopenUi = isUiActive(), manual = false)
                return
            }
        }
        mainPostedAtMs = now
        Ui.main.post { mainBeatAtMs = System.currentTimeMillis() }

        // 2) Input executor hang check
        if (inputBeatAtMs < inputPostedAtMs && now - inputPostedAtMs > 14_000L) {
            BlackBox.bump("selfheal.input_hang")
            if (Cfg.autoForceRestart) {
                forceRestartProcess(ctx, "input_thread_deadlock_${(now - inputPostedAtMs) / 1000}s", reopenUi = isUiActive(), manual = false)
                return
            }
        }
        inputPostedAtMs = now
        Input.pingExecutor { inputBeatAtMs = System.currentTimeMillis() }

        // 3) Real TCP HTTP self-probe
        val httpOk = probeLocalHttp(Cfg.activePort)
        if (httpOk) {
            lastHttpOkAtMs = now
            httpFailStreak = 0
        } else {
            httpFailStreak++
            BlackBox.bump("selfheal.http_probe_fail")
            if (httpFailStreak == 1) {
                BlackBox.record("W", "SELF_HEAL", "HTTP self-probe failed — trying soft server restart", "port" to Cfg.activePort)
                try {
                    ServerService.softRecoverFromWatchdog(ctx)
                } catch (_: Exception) {
                }
            } else if (httpFailStreak >= 2 && Cfg.autoForceRestart) {
                forceRestartProcess(ctx, "http_unresponsive_streak_$httpFailStreak", reopenUi = isUiActive(), manual = false)
                return
            }
        }

        // 4) Companion capture stall check
        if (Screen.running && Screen.mode == "root_surface_control" && Screen.lastPacketAtMs > 0L) {
            val staleMs = now - Screen.lastPacketAtMs
            if (staleMs > 15_000L) {
                BlackBox.bump("selfheal.cap_stall")
                BlackBox.record("W", "SELF_HEAL", "SurfaceControl capture stalled — restarting capture", "staleMs" to staleMs)
                Screen.ensureStartedForActiveDisplay(ctx)
            }
        }
    }

    private fun isUiActive(): Boolean = MainActivity.activeRef?.get()?.let { !it.isFinishing } == true

    private fun probeLocalHttp(port: Int): Boolean {
        if (port !in 1024..65535) return false
        var s: Socket? = null
        return try {
            s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", port), 1500)
            s.soTimeout = 2000
            val out = s.getOutputStream()
            out.write("GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val br = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
            val status = br.readLine() ?: ""
            status.contains(" 200")
        } catch (_: Exception) {
            false
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }

    private fun canAutoRestartWithinBudget(now: Long): Boolean {
        return try {
            val arr = JSONArray(Cfg.healBurstJson)
            val recent = ArrayList<Long>()
            for (i in 0 until arr.length()) {
                val t = arr.optLong(i, 0L)
                if (now - t in 0L..90_000L) recent.add(t)
            }
            if (recent.size >= 4) {
                false
            } else {
                recent.add(now)
                val out = JSONArray()
                for (t in recent) out.put(t)
                Cfg.healBurstJson = out.toString()
                true
            }
        } catch (_: Exception) {
            true
        }
    }

    /** Called synchronously by BlackBox uncaught exception handler on fatal crash. */
    fun onUncaughtCrash(ctx: Context, err: Throwable) {
        if (!Cfg.serverEnabled || ServerService.intentionalStop || !Cfg.watchdogEnabled || !Cfg.autoForceRestart) return
        val now = System.currentTimeMillis()
        if (!canAutoRestartWithinBudget(now)) {
            BlackBox.record("W", "SELF_HEAL", "Crash revive skipped (anti-loop budget exhausted)")
            return
        }
        Cfg.healCount = Cfg.healCount + 1
        Cfg.lastHealReason = "crash:${err.javaClass.simpleName}:${err.message}".take(160)
        Cfg.lastHealAtMs = now
        Cfg.reopenMainOnHeal = isUiActive()
        WatchdogReceiver.scheduleForceRevive(ctx, 1200L, Cfg.reopenMainOnHeal)
        WatchdogReceiver.scheduleForceRevive(ctx, 3500L, false)
    }

    /** Performs synchronous persistence + overlapping exact alarms + forced OS process kill & restart. */
    fun forceRestartProcess(ctx: Context, reason: String, reopenUi: Boolean = false, manual: Boolean = false) {
        if (!restarting.compareAndSet(false, true)) return
        val now = System.currentTimeMillis()
        if (!manual && !canAutoRestartWithinBudget(now)) {
            BlackBox.record("W", "SELF_HEAL", "Auto force-restart paused to avoid boot loop", "reason" to reason)
            restarting.set(false)
            return
        }
        Cfg.init(ctx)
        Cfg.healCount = Cfg.healCount + 1
        Cfg.lastHealReason = reason
        Cfg.lastHealAtMs = now
        Cfg.reopenMainOnHeal = reopenUi
        BlackBox.bump("selfheal.force_restart")
        BlackBox.record("E", "SELF_HEAL", "Executing FORCED process restart", "reason" to reason, "manual" to manual, "reopenUi" to reopenUi, "count" to Cfg.healCount)

        // Schedule dual overlapping OS alarms so revival works reliably even on Samsung One UI
        WatchdogReceiver.scheduleForceRevive(ctx.applicationContext, 1200L, reopenUi)
        WatchdogReceiver.scheduleForceRevive(ctx.applicationContext, 3500L, false)

        // Best-effort quick teardown bounded to 250ms so locks/sockets release without blocking on deadlocks
        val cleanup = thread(isDaemon = true) {
            try { RootBridge.stop() } catch (_: Throwable) {}
            try { AdbBridge.disconnect() } catch (_: Throwable) {}
            try { Screen.stop() } catch (_: Throwable) {}
            try { ServerService.http?.stop() } catch (_: Throwable) {}
        }
        try { cleanup.join(250L) } catch (_: Throwable) {}
        try { Thread.sleep(150L) } catch (_: Throwable) {}

        Process.killProcess(Process.myPid())
        try { System.exit(10) } catch (_: Throwable) {}
        Runtime.getRuntime().halt(10)
    }
}
