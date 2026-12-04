package com.localdrop.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.Display
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Module 4: Persistent Foreground Service + 5s Watchdog + Network/IP Watcher + Auto-Restart.
 */
class ServerService : Service() {
    companion object {
        const val ACT_START = "start"
        const val ACT_RESTART = "restart"
        const val ACT_PROJ = "projection"
        const val ACT_STOP = "stop"
        const val ACT_SHOW_QR = "show_qr"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_DISPLAY = "display_id"
        private const val CH = "localdrop"

        @Volatile var http: HttpServer? = null
            private set
        @Volatile var serviceAlive = false
            private set
        @Volatile var intentionalStop = false
            private set
        @Volatile var wsClientsCount = 0
        @Volatile private var inst: ServerService? = null

        fun start(ctx: Context, i: Intent) {
            Cfg.init(ctx)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun updateNotificationNow() {
            inst?.refreshNotification()
        }

        fun softRecoverFromWatchdog(ctx: Context) {
            val s = inst
            if (s == null) {
                start(ctx, Intent(ctx, ServerService::class.java).setAction(ACT_RESTART))
            } else {
                s.restartHttpAndDiscovery()
                Input.releaseAll()
            }
        }

        fun broadcastStatus() {
            val st = DisplayController.state
            Api.broadcastWs(st.toJson()
                .put("ip", Util.ip())
                .put("port", Cfg.activePort)
                .put("clients", wsClientsCount)
                .put("quality", Cfg.qualityName())
                .put("default_input", Cfg.defaultInputMode)
                .put("root", RootBridge.alive)
                .put("priv_mode", RootBridge.privMode)
                .put("uid", RootBridge.uid)
                .put("adb_connected", AdbBridge.connected)
                .put("adb_host", Cfg.adbHost)
                .put("adb_port", Cfg.adbPort)
                .put("input", InputService.inst != null)
                .put("auto_force_restart", Cfg.autoForceRestart)
                .put("heal_count", Cfg.healCount)
                .put("last_heal_reason", Cfg.lastHealReason)
                .put("phone_text_scale", Cfg.phoneTextScale.toDouble())
                .put("dex_text_scale", Cfg.dexTextScale.toDouble())
                .put("set_display_id", RootBridge.supportsDisplayId)
                .put("capture_mode", Screen.mode)
                .put("screen", Screen.running)
                .put("error", Cfg.lastError))
        }
    }

    private var mdns: Mdns? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var mcast: WifiManager.MulticastLock? = null

    private var watchdogExec: ScheduledExecutorService? = null
    private var cm: ConnectivityManager? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null

    @Volatile private var lastIp = ""
    @Volatile private var lastNotifSig = ""

    private val displayCb: (DisplayController.State, Boolean) -> Unit = { st, changed ->
        if (changed) {
            Input.onDisplayChanged(st)
            Screen.onDisplayChanged(st)
            StudioOverlay.onDisplayChanged()
            QrOverlayManager.refreshIfShowing()
            broadcastStatus()
            refreshNotification()
            if (st.mode == "dex" && StudioDb.kioskAutostartDex()) {
                StudioStageActivity.launchKiosk(this)
            }
        } else if (Screen.running && Screen.captureDisplayId != st.displayId) {
            Screen.onDisplayChanged(st)
            broadcastStatus()
            refreshNotification()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
        serviceAlive = true
        Cfg.init(this)
        BlackBox.init(this)
        Store.init(this)
        Db.init(this)
        StudioDb.init(this)
        DisplayController.init(this)
        AdbBridge.init(this)
        RootBridge.init(this)
        Screen.init(this)
        Input.init(this)
        QrOverlayManager.init(this)
        StudioOverlay.init(this)
        BlackBox.record("STATE", "SERVICE", "ServerService created", "display" to DisplayController.state.displayId)

        DisplayController.addListener(displayCb)
        Input.onError = { err ->
            Api.broadcastWs(JSONObject().put("type", "error").put("error", err))
        }
        Screen.onStatusChanged = {
            broadcastStatus()
            refreshNotification()
        }
        Screen.onRevokedOrNeedsRegrant = { targetDid ->
            Api.broadcastWs(JSONObject().put("type", "screen_error").put("display", targetDid).put("error", Screen.lastError))
            refreshNotification()
        }
        CommandRouter.onServerRestartRequested = {
            restartHttpAndDiscovery()
        }
        CommandRouter.onDisplayModeChanged = {
            broadcastStatus()
            refreshNotification()
        }
        registerNetworkWatcher()
        startWatchdogLoop()
        SelfHeal.start(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Cfg.init(this)
        startForeground(1, notification())

        when (intent?.action) {
            ACT_STOP -> {
                BlackBox.record("STATE", "SERVICE", "Received ACT_STOP")
                intentionalStop = true
                WatchdogReceiver.cancel(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACT_SHOW_QR -> {
                QrOverlayManager.showEverywhere(this)
                if (Cfg.serverEnabled) startServerIfNeeded()
                return START_STICKY
            }
            ACT_RESTART -> {
                intentionalStop = false
                restartHttpAndDiscovery()
                return START_STICKY
            }
            ACT_PROJ -> {
                intentionalStop = false
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val did = intent.getIntExtra(EXTRA_DISPLAY, DisplayController.state.displayId)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data != null) Screen.start(this, code, data, did)
            }
        }

        if (!Cfg.serverEnabled) {
            intentionalStop = true
            WatchdogReceiver.cancel(this)
            stopSelf()
            return START_NOT_STICKY
        }

        intentionalStop = false
        startServerIfNeeded()
        StudioOverlay.syncKeepScreenOn()
        if (Cfg.watchdogEnabled) WatchdogReceiver.scheduleNext(this, 15_000L)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!intentionalStop && Cfg.serverEnabled && Cfg.watchdogEnabled) {
            WatchdogReceiver.scheduleNext(applicationContext, 1000L)
        }
    }

    private fun startServerIfNeeded() {
        lastIp = Util.ip()
        if (http?.running == true) {
            refreshNotification()
            return
        }
        val api = Api(applicationContext)
        val wanted = Cfg.port
        val s = HttpServer(wanted, autoIncrement = true, onBound = { actualPort ->
            Cfg.activePort = actualPort
            reRegisterDiscovery()
            QrOverlayManager.refreshIfShowing()
            refreshNotification()
            broadcastStatus()
        }) { api.handle(it) }
        s.start()
        http = s

        reRegisterDiscovery()
        acquireLocks()

        // Try starting privileged companion (Root su OR internal ADB uid=2000) + SurfaceControl capture
        Thread({
            if ((Cfg.useRoot || Cfg.adbAutoConnect) && RootBridge.startIfNeeded(false)) {
                Screen.ensureStartedForActiveDisplay(applicationContext)
                broadcastStatus()
                refreshNotification()
            }
        }, "priv-init").apply { isDaemon = true; start() }
    }

    private fun restartHttpAndDiscovery() {
        http?.stop()
        http = null
        startServerIfNeeded()
    }

    private fun reRegisterDiscovery() {
        mdns?.shutdown()
        mdns = Mdns(Cfg.mdnsHost()).also { it.start() }
        DiscoveryBeacon.start()
        DiscoveryBeacon.sendBroadcastNow()
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) {}
        registerNsd()
    }

    private fun acquireLocks() {
        try {
            if (wake == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localdrop:server").also { it.acquire() }
            }
            if (wifi == null || mcast == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "localdrop:wifi").also { it.acquire() }
                mcast = wm.createMulticastLock("localdrop:mdns").also {
                    it.setReferenceCounted(false)
                    it.acquire()
                }
            }
        } catch (_: Exception) {
        }
    }

    /** Shows up as "_http._tcp" in network scanner apps. */
    private fun registerNsd() {
        try {
            val info = NsdServiceInfo()
            info.serviceName = "LocalDrop " + Cfg.name
            info.serviceType = "_http._tcp."
            info.port = Cfg.activePort
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo?) {}
                override fun onRegistrationFailed(si: NsdServiceInfo?, err: Int) {}
                override fun onServiceUnregistered(si: NsdServiceInfo?) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo?, err: Int) {}
            }
            val m = getSystemService(Context.NSD_SERVICE) as NsdManager
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            nsd = m
            nsdListener = l
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ 5s Watchdog + Network Observer
    private fun startWatchdogLoop() {
        watchdogExec?.shutdownNow()
        val ex = Executors.newSingleThreadScheduledExecutor()
        watchdogExec = ex
        ex.scheduleAtFixedRate({
            try {
                if (!Cfg.serverEnabled || intentionalStop) return@scheduleAtFixedRate
                if (Cfg.watchdogEnabled && http?.running != true) {
                    Cfg.lastError = "Watchdog restarted stopped HTTP server"
                    BlackBox.bump("watchdog.revive")
                    BlackBox.record("W", "WATCHDOG", "HTTP server down — restarting inside ServerService")
                    startServerIfNeeded()
                }
                val ipNow = Util.ip()
                if (ipNow != lastIp) {
                    onNetworkIpChanged(ipNow)
                }
                if (Cfg.watchdogEnabled && (Cfg.useRoot || Cfg.adbAutoConnect) && !RootBridge.alive && !RootBridge.tried) {
                    if (RootBridge.startIfNeeded(false)) {
                        Screen.ensureStartedForActiveDisplay(applicationContext)
                        broadcastStatus()
                    }
                }
                if (Cfg.watchdogEnabled && RootBridge.alive && RootBridge.supportsSurfaceControl && !RootBridge.rootCaptureFailed && !Screen.running) {
                    Screen.ensureStartedForActiveDisplay(applicationContext)
                }
                refreshNotification()
            } catch (_: Exception) {
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    private fun registerNetworkWatcher() {
        try {
            val c = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm = c
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = checkIp()
                override fun onLost(network: Network) = checkIp()
                override fun onCapabilitiesChanged(network: Network, nc: android.net.NetworkCapabilities) = checkIp()
                private fun checkIp() {
                    val ipNow = Util.ip()
                    if (ipNow != lastIp) onNetworkIpChanged(ipNow)
                }
            }
            netCb = cb
            if (Build.VERSION.SDK_INT >= 24) {
                c.registerDefaultNetworkCallback(cb)
            } else {
                c.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            }
        } catch (_: Exception) {
        }
    }

    private fun onNetworkIpChanged(newIp: String) {
        lastIp = newIp
        reRegisterDiscovery()
        QrOverlayManager.refreshIfShowing()
        refreshNotification()
        Api.broadcastWs(JSONObject()
            .put("type", "network")
            .put("ip", newIp)
            .put("port", Cfg.activePort)
            .put("url", "http://$newIp:${Cfg.activePort}"))
    }

    override fun onDestroy() {
        BlackBox.record("STATE", "SERVICE", "ServerService onDestroy", "intentionalStop" to intentionalStop)
        serviceAlive = false
        SelfHeal.stop()
        if (inst === this) inst = null
        DisplayController.removeListener(displayCb)
        try { netCb?.let { cm?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
        watchdogExec?.shutdownNow()
        watchdogExec = null
        http?.stop()
        http = null
        Screen.stop()
        QrOverlayManager.hideDexOverlay()
        mdns?.shutdown()
        mdns = null
        DiscoveryBeacon.stop()
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) {}
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        try { mcast?.release() } catch (_: Exception) {}
        if (!intentionalStop && Cfg.serverEnabled && Cfg.watchdogEnabled) {
            WatchdogReceiver.scheduleNext(applicationContext, 1000L)
        }
        super.onDestroy()
    }

    private fun refreshNotification() {
        val ip = Util.ip()
        val port = Cfg.activePort
        val st = DisplayController.state
        val sig = "$ip:$port|${st.mode}|${st.displayId}|$wsClientsCount|${Screen.running}"
        if (sig == lastNotifSig) return
        lastNotifSig = sig
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(1, notification())
        } catch (_: Exception) {
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), piFlags)
        val showQrPi = PendingIntent.getService(
            this, 2,
            Intent(this, ServerService::class.java).setAction(ACT_SHOW_QR),
            piFlags,
        )

        val ip = Util.ip()
        val port = Cfg.activePort
        val st = DisplayController.state
        val title = "Studio Server Running - $ip:$port"
        val text = "Mode: ${st.mode.uppercase()} (Display ${st.displayId}, ${st.width}×${st.height})  ·  Clients: $wsClientsCount"

        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_app)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 20) {
            @Suppress("DEPRECATION")
            b.addAction(0, "Show QR", showQrPi)
        }
        return b.build()
    }
}
