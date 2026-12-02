package com.localdrop.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Keeps the server alive in the background (foreground service + notification). */
class ServerService : Service() {
    companion object {
        const val ACT_START = "start"
        const val ACT_PROJ = "projection"
        const val ACT_STOP = "stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_DISPLAY = "display_id"
        private const val CH = "localdrop"

        @Volatile var http: HttpServer? = null
            private set

        fun start(ctx: Context, i: Intent) {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private var mdns: Mdns? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var mcast: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Cfg.init(this)
        Store.init(this)
        Db.init(this)
        Input.init(this)
        startForeground(1, notification())
        when (intent?.action) {
            ACT_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACT_PROJ -> {
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val did = intent.getIntExtra(EXTRA_DISPLAY, android.view.Display.DEFAULT_DISPLAY)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data != null) Screen.start(this, code, data, did)
            }
        }
        startServer()
        return START_STICKY
    }

    private fun startServer() {
        if (http?.running == true) return
        val api = Api(applicationContext)
        val s = HttpServer(Cfg.PORT) { api.handle(it) }
        s.start()
        http = s

        mdns?.shutdown()
        mdns = Mdns(Cfg.mdnsHost()).also { it.start() }
        registerNsd()

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localdrop:server").also { it.acquire() }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "localdrop:wifi").also { it.acquire() }
            mcast = wm.createMulticastLock("localdrop:mdns").also {
                it.setReferenceCounted(false)
                it.acquire()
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
            info.port = Cfg.PORT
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

    override fun onDestroy() {
        http?.stop()
        http = null
        Screen.stop()
        mdns?.shutdown()
        mdns = null
        try {
            nsdListener?.let { nsd?.unregisterService(it) }
        } catch (_: Exception) {
        }
        try {
            wake?.release()
        } catch (_: Exception) {
        }
        try {
            wifi?.release()
        } catch (_: Exception) {
        }
        try {
            mcast?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_app)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("http://${Util.ip()}:${Cfg.PORT}  |  ${Cfg.mdnsHost()}")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
