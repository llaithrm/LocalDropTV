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

    /** One finger on the remote follows live (Android 8+); off = replayed when it lifts. */
    var liveTouch: Boolean
        get() = p().getBoolean("live_touch", true)
        set(v) = p().edit().putBoolean("live_touch", v).apply()

    var notify: Boolean
        get() = p().getBoolean("notify", true)
        set(v) = p().edit().putBoolean("notify", v).apply()

    /** Stream quality when controlling another device: 0 fast, 1 balanced, 2 sharp. */
    var quality: Int
        get() = p().getInt("quality", 1)
        set(v) = p().edit().putInt("quality", v.coerceIn(0, 2)).apply()

    /** Mouse (touchpad) speed. */
    var sens: Float
        get() = p().getFloat("sens", 1.6f)
        set(v) = p().edit().putFloat("sens", v.coerceIn(0.5f, 4f)).apply()

    /** Default control mode on the control screen: true = direct touch, false = mouse. */
    var directTouch: Boolean
        get() = p().getBoolean("direct_touch", true)
        set(v) = p().edit().putBoolean("direct_touch", v).apply()

    private fun randomHex(n: Int): String {
        val r = java.security.SecureRandom()
        val b = ByteArray(n)
        r.nextBytes(b)
        return Util.hex(b)
    }

    /** This device's id / key when it talks to other LocalDrop servers. */
    val cid: String
        get() = p().getString("cid", null) ?: randomHex(6).also { p().edit().putString("cid", it).apply() }
    val dkey: String
        get() = p().getString("dkey", null) ?: randomHex(16).also { p().edit().putString("dkey", it).apply() }

    fun token(host: String): String = p().getString("tok_$host", "") ?: ""
    fun setToken(host: String, t: String) = p().edit().putString("tok_$host", t).apply()

    /** Devices the user connected to before: JSON array of {ip, port, name, platform}. */
    var savedHosts: String
        get() = p().getString("hosts", "[]") ?: "[]"
        set(v) = p().edit().putString("hosts", v).apply()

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
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealMetrics(dm)
            intArrayOf(
                dm.widthPixels.coerceAtLeast(1),
                dm.heightPixels.coerceAtLeast(1),
                dm.densityDpi.coerceAtLeast(1),
            )
        } catch (_: Exception) {
            intArrayOf(1080, 1920, 320)
        }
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
