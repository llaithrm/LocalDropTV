package com.localdrop.tv

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Collections

/** Settings kept on the phone. */
object Cfg {
    const val DEFAULT_PORT = 8765
    const val VERSION = "2.0.0-studio"

    const val MODE_AUTO = "auto"
    const val MODE_PHONE = "phone"
    const val MODE_DEX = "dex"

    const val INPUT_MOUSE = "mouse"
    const val INPUT_TOUCH = "touch"

    @Volatile var activePort: Int = DEFAULT_PORT
    @Volatile var lastError: String = ""

    /** Live bound HTTP/WS port (updates automatically if requested port was busy). */
    val PORT: Int get() = activePort

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("localdrop", Context.MODE_PRIVATE)
        if (activePort == DEFAULT_PORT && port != DEFAULT_PORT) activePort = port
    }

    private fun p(): SharedPreferences = prefs ?: throw IllegalStateException("Cfg.init not called")

    var serverEnabled: Boolean
        get() = p().getBoolean("server_enabled", true)
        set(v) = p().edit().putBoolean("server_enabled", v).apply()

    var port: Int
        get() = p().getInt("server_port", DEFAULT_PORT).coerceIn(1024, 65535)
        set(v) = p().edit().putInt("server_port", v.coerceIn(1024, 65535)).apply()

    var name: String
        get() = p().getString("name", null)?.takeIf { it.isNotBlank() } ?: ("TV " + Build.MODEL)
        set(v) = p().edit().putString("name", v.trim().take(40)).apply()

    var password: String
        get() = p().getString("password", "") ?: ""
        set(v) = p().edit().putString("password", v).apply()

    var autostart: Boolean
        get() = p().getBoolean("autostart", true)
        set(v) = p().edit().putBoolean("autostart", v).apply()

    var autoStartOnLaunch: Boolean
        get() = p().getBoolean("auto_start_launch", true)
        set(v) = p().edit().putBoolean("auto_start_launch", v).apply()

    /** Ask to start screen sharing automatically when opening LocalDrop TV. */
    var autoScreen: Boolean
        get() = p().getBoolean("auto_screen", false)
        set(v) = p().edit().putBoolean("auto_screen", v).apply()

    /**
     * Display routing mode: "auto" | "phone" | "dex"
     * Synced with targetDisplay (-1 = auto, 0 = phone, -2 = prefer DeX).
     */
    var controlMode: String
        get() {
            val saved = p().getString("control_mode", null)
            if (saved == MODE_AUTO || saved == MODE_PHONE || saved == MODE_DEX) return saved
            return when (targetDisplay) {
                0 -> MODE_PHONE
                -2 -> MODE_DEX
                else -> MODE_AUTO
            }
        }
        set(v) {
            val clean = when (v.lowercase()) {
                MODE_PHONE -> MODE_PHONE
                MODE_DEX -> MODE_DEX
                else -> MODE_AUTO
            }
            p().edit()
                .putString("control_mode", clean)
                .putInt("target_display", when (clean) {
                    MODE_PHONE -> 0
                    MODE_DEX -> -2
                    else -> -1
                })
                .apply()
        }

    /**
     * Preferred display for capture/touch:
     * -1 = auto (follow DeX if active), -2 = force DeX/external display, 0 = force phone display.
     */
    var targetDisplay: Int
        get() = p().getInt("target_display", -1)
        set(v) = p().edit().putInt("target_display", v).apply()

    /** Default controller input mode: "mouse" or "touch". */
    var defaultInputMode: String
        get() {
            val saved = p().getString("default_input_mode", null)
            if (saved == INPUT_MOUSE || saved == INPUT_TOUCH) return saved
            return if (directTouch) INPUT_TOUCH else INPUT_MOUSE
        }
        set(v) {
            val clean = if (v.equals(INPUT_MOUSE, true)) INPUT_MOUSE else INPUT_TOUCH
            p().edit()
                .putString("default_input_mode", clean)
                .putBoolean("direct_touch", clean == INPUT_TOUCH)
                .apply()
        }

    /** Show QR popup automatically on every app launch (first launch always shows it once). */
    var showQrOnLaunch: Boolean
        get() = p().getBoolean("show_qr_launch", false)
        set(v) = p().edit().putBoolean("show_qr_launch", v).apply()

    var firstLaunchDone: Boolean
        get() = p().getBoolean("first_launch_done", false)
        set(v) { p().edit().putBoolean("first_launch_done", v).commit() }

    var keepScreenOn: Boolean
        get() = p().getBoolean("keep_screen_on", true)
        set(v) = p().edit().putBoolean("keep_screen_on", v).apply()

    var watchdogEnabled: Boolean
        get() = p().getBoolean("watchdog_enabled", true)
        set(v) = p().edit().putBoolean("watchdog_enabled", v).apply()

    var autoForceRestart: Boolean
        get() = p().getBoolean("auto_force_restart", true)
        set(v) = p().edit().putBoolean("auto_force_restart", v).apply()

    var healCount: Int
        get() = p().getInt("heal_count", 0)
        set(v) { p().edit().putInt("heal_count", v).commit() }

    var lastHealReason: String
        get() = p().getString("last_heal_reason", "") ?: ""
        set(v) { p().edit().putString("last_heal_reason", v.take(180)).commit() }

    var lastHealAtMs: Long
        get() = p().getLong("last_heal_at_ms", 0L)
        set(v) { p().edit().putLong("last_heal_at_ms", v).commit() }

    var healBurstJson: String
        get() = p().getString("heal_burst_json", "[]") ?: "[]"
        set(v) { p().edit().putString("heal_burst_json", v).commit() }

    var reopenMainOnHeal: Boolean
        get() = p().getBoolean("reopen_main_on_heal", false)
        set(v) { p().edit().putBoolean("reopen_main_on_heal", v).commit() }

    var adbHost: String
        get() = p().getString("adb_host", "127.0.0.1")?.ifBlank { "127.0.0.1" } ?: "127.0.0.1"
        set(v) = p().edit().putString("adb_host", v.trim().ifEmpty { "127.0.0.1" }).apply()

    var adbPort: Int
        get() = p().getInt("adb_port", 5555).coerceIn(1, 65535)
        set(v) = p().edit().putInt("adb_port", v.coerceIn(1, 65535)).apply()

    var adbAutoConnect: Boolean
        get() = p().getBoolean("adb_auto_connect", true)
        set(v) = p().edit().putBoolean("adb_auto_connect", v).apply()

    var customCommands: String
        get() = p().getString("custom_commands", "[]") ?: "[]"
        set(v) = p().edit().putString("custom_commands", v).apply()

    var useRoot: Boolean
        get() = p().getBoolean("use_root", true)
        set(v) = p().edit().putBoolean("use_root", v).apply()

    /** One finger on the remote follows live (Android 8+); off = replayed when it lifts. */
    var liveTouch: Boolean
        get() = p().getBoolean("live_touch", true)
        set(v) = p().edit().putBoolean("live_touch", v).apply()

    var notify: Boolean
        get() = p().getBoolean("notify", true)
        set(v) = p().edit().putBoolean("notify", v).apply()

    /** Deep command trace mode: logs every pointer move & daemon ACK directly to BlackBox disk log. */
    var deepTrace: Boolean
        get() = p().getBoolean("blackbox_deep_trace", false)
        set(v) = p().edit().putBoolean("blackbox_deep_trace", v).apply()

    /** Stream quality: 0 = Low, 1 = Medium, 2 = High. */
    var quality: Int
        get() = p().getInt("quality", 1).coerceIn(0, 2)
        set(v) = p().edit().putInt("quality", v.coerceIn(0, 2)).apply()

    fun qualityName(): String = when (quality) {
        0 -> "low"
        2 -> "high"
        else -> "medium"
    }

    fun setQualityByName(q: String) {
        quality = when (q.lowercase()) {
            "low", "0", "fast" -> 0
            "high", "2", "sharp" -> 2
            else -> 1
        }
    }

    fun streamMaxW(): Int = when (quality) { 0 -> 640; 2 -> 1920; else -> 1280 }
    fun streamFps(): Int = when (quality) { 0 -> 15; 2 -> 30; else -> 25 }
    fun streamJpegQ(): Int = when (quality) { 0 -> 45; 2 -> 85; else -> 68 }
    fun streamBitrate(): Int = when (quality) { 0 -> 1_500_000; 2 -> 8_000_000; else -> 4_000_000 }

    /** Mouse (touchpad) speed. */
    var sens: Float
        get() = p().getFloat("sens", 1.6f)
        set(v) = p().edit().putFloat("sens", v.coerceIn(0.5f, 4f)).apply()

    /** Per-display text scaling (Phone D0 vs DeX / TV external display). */
    var phoneTextScale: Float
        get() = p().getFloat("phone_text_scale", 1.0f).coerceIn(0.75f, 1.8f)
        set(v) = p().edit().putFloat("phone_text_scale", v.coerceIn(0.75f, 1.8f)).apply()

    var dexTextScale: Float
        get() = p().getFloat("dex_text_scale", 1.45f).coerceIn(1.0f, 2.2f)
        set(v) = p().edit().putFloat("dex_text_scale", v.coerceIn(1.0f, 2.2f)).apply()

    /** Default control mode on the control screen: true = direct touch, false = mouse. */
    var directTouch: Boolean
        get() = p().getBoolean("direct_touch", true)
        set(v) = p().edit().putBoolean("direct_touch", v).apply()

    /** Hardware volume buttons on controller device adjust remote volume while in ControlActivity. */
    var remoteVolumeKeys: Boolean
        get() = p().getBoolean("remote_vol_keys", true)
        set(v) = p().edit().putBoolean("remote_vol_keys", v).apply()

    /** Relay mouse movement/clicks as relative DeX Touchpad gestures on Display 0 (Android 9 DeX helper). */
    var dexPadMode: Boolean
        get() = p().getBoolean("dex_pad_mode", false)
        set(v) = p().edit().putBoolean("dex_pad_mode", v).apply()

    /** Manually added custom apps/links for quick remote launching: JSON array of {name, target}. */
    var customApps: String
        get() = p().getString("custom_apps", "[]") ?: "[]"
        set(v) = p().edit().putString("custom_apps", v).apply()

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

    class DisplayInfo(
        val id: Int,
        val name: String,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val isDefault: Boolean,
        val layerStack: Int = id,
        val valid: Boolean = true,
    )

    fun displayLayerStack(d: Display): Int {
        return try {
            val diCls = Class.forName("android.view.DisplayInfo")
            val di = diCls.getDeclaredConstructor().newInstance()
            val m = Display::class.java.getMethod("getDisplayInfo", diCls)
            val ok = m.invoke(d, di) as? Boolean ?: false
            if (ok) diCls.getField("layerStack").getInt(di) else d.displayId
        } catch (_: Exception) {
            d.displayId
        }
    }

    /** Lists connected valid displays (Phone display 0 + DeX/HDMI secondary display). */
    fun displays(ctx: Context): List<DisplayInfo> {
        val out = ArrayList<DisplayInfo>()
        try {
            val dm = ctx.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            for (d in dm.displays) {
                if (!d.isValid) continue
                val dn = d.name ?: ""
                if (dn.startsWith("localdrop", ignoreCase = true) || dn == "LocalDropCap") continue
                if (d.displayId != Display.DEFAULT_DISPLAY && (d.flags and Display.FLAG_PRIVATE) != 0) continue
                if (d.displayId != Display.DEFAULT_DISPLAY && d.state == Display.STATE_OFF) continue
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                d.getRealMetrics(m)
                if (m.widthPixels > 0 && m.heightPixels > 0) {
                    @Suppress("DEPRECATION")
                    val rot = try { d.rotation } catch (_: Exception) { 0 }
                    val ls = displayLayerStack(d)
                    out.add(DisplayInfo(
                        d.displayId,
                        d.name ?: if (d.displayId == Display.DEFAULT_DISPLAY) "Phone" else "Display ${d.displayId}",
                        m.widthPixels,
                        m.heightPixels,
                        m.densityDpi.coerceAtLeast(1),
                        d.displayId == Display.DEFAULT_DISPLAY,
                        layerStack = ls,
                        valid = d.isValid,
                    ))
                    val unused = rot
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun externalDisplay(ctx: Context): DisplayInfo? {
        val all = displays(ctx)
        return all.firstOrNull { it.id == 1 } ?: all.firstOrNull { !it.isDefault }
    }

    /**
     * Resolves active display per Part 1 & Settings Control Mode:
     * - Force Phone: Display 0
     * - Force DeX: external/DeX display if connected, else Display 0
     * - Auto: if valid external display (Display 1+) exists -> ActiveDisplay = its ID, else 0
     */
    fun resolveDisplayId(ctx: Context, @Suppress("UNUSED_PARAMETER") fallbackId: Int = Display.DEFAULT_DISPLAY): Int {
        val all = displays(ctx)
        val ext = all.firstOrNull { it.id == 1 } ?: all.firstOrNull { !it.isDefault }
        return when (Cfg.controlMode) {
            Cfg.MODE_PHONE -> Display.DEFAULT_DISPLAY
            Cfg.MODE_DEX -> ext?.id ?: Display.DEFAULT_DISPLAY
            else -> ext?.id ?: Display.DEFAULT_DISPLAY
        }
    }

    @Suppress("DEPRECATION")
    fun currentDisplayId(ctx: Context): Int {
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                ctx.display?.displayId ?: Display.DEFAULT_DISPLAY
            } else if (ctx is Activity) {
                ctx.windowManager.defaultDisplay?.displayId ?: Display.DEFAULT_DISPLAY
            } else {
                val wm = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.defaultDisplay?.displayId ?: Display.DEFAULT_DISPLAY
            }
        } catch (_: Exception) {
            Display.DEFAULT_DISPLAY
        }
    }

    fun isDexActive(ctx: Context): Boolean {
        val desk = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK
        return desk || displays(ctx).any { !it.isDefault }
    }

    /** Real size of [displayId] in pixels: [width, height, dpi]. */
    fun displaySize(ctx: Context, displayId: Int = Display.DEFAULT_DISPLAY): IntArray {
        try {
            val dm = ctx.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val d = dm.getDisplay(displayId) ?: dm.getDisplay(Display.DEFAULT_DISPLAY)
            if (d != null) {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                d.getRealMetrics(m)
                if (m.widthPixels > 0 && m.heightPixels > 0) {
                    return intArrayOf(m.widthPixels, m.heightPixels, m.densityDpi.coerceAtLeast(1))
                }
            }
        } catch (_: Exception) {
        }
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

    /** Real size of the phone's own display in pixels: [width, height, dpi]. */
    fun realSize(ctx: Context): IntArray = displaySize(ctx, Display.DEFAULT_DISPLAY)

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
