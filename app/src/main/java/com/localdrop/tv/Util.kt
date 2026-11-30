package com.localdrop.tv

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Collections

/** Settings kept on the phone. */
object Cfg {
    const val PORT = 8765
    const val VERSION = "1.0.0-android"

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("localdrop", Context.MODE_PRIVATE)
    }

    private fun p(): SharedPreferences = prefs ?: throw IllegalStateException("Cfg.init not called")

    var name: String
        get() = p().getString("name", null)?.takeIf { it.isNotBlank() } ?: ("TV " + Build.MODEL)
        set(v) = p().edit().putString("name", v.trim().take(40)).apply()

    var password: String
        get() = p().getString("password", "") ?: ""
        set(v) = p().edit().putString("password", v).apply()

    var autostart: Boolean
        get() = p().getBoolean("autostart", false)
        set(v) = p().edit().putBoolean("autostart", v).apply()

    /** "tv-sm-g955f.local" - the name other devices can type instead of the IP. */
    fun mdnsHost(): String = Util.hostLabel(name) + ".local"

    /** Token the web page keeps after a correct password ("" = no password set). */
    fun authToken(): String {
        val pw = password
        return if (pw.isEmpty()) "" else Util.sha256("localdrop-tv:$pw").take(32)
    }
}

object Util {
    /** IPv4 addresses of this phone, Wi-Fi / hotspot first. */
    fun ips(): List<String> {
        val first = ArrayList<String>()
        val rest = ArrayList<String>()
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in Collections.list(ifs)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val s = a.hostAddress ?: continue
                    val n = ni.name ?: ""
                    if (n.startsWith("wlan") || n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("eth")) first.add(s) else rest.add(s)
                }
            }
        } catch (_: Exception) {
        }
        return first + rest
    }

    fun ip(): String = ips().firstOrNull() ?: "127.0.0.1"

    fun ssid(ctx: Context): String {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val s = wm.connectionInfo?.ssid ?: return ""
            val t = s.trim('"')
            if (t.contains("unknown ssid", true) || t == "0x") "" else t
        } catch (_: Exception) {
            ""
        }
    }

    /** Real size of the phone's own display in pixels: [width, height, dpi]. */
    fun realSize(ctx: Context): IntArray {
        val wm = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02x", x.toInt() and 0xff))
        return sb.toString()
    }

    fun md5(s: String): String = hex(MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)))
    fun sha256(s: String): String = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)))

    fun hostLabel(name: String): String {
        val sb = StringBuilder()
        for (c in name.lowercase()) {
            if (c in 'a'..'z' || c in '0'..'9') sb.append(c) else sb.append('-')
        }
        val s = sb.toString().replace(Regex("-+"), "-").trim('-')
        return if (s.isEmpty()) "localdrop-tv" else s.take(40).trim('-')
    }
}
