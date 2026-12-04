package com.localdrop.tv

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import kotlin.concurrent.thread

/**
 * Pure-Kotlin internal ADB-over-Network (TCP v1) client + Custom Commands engine.
 *
 * Allows connecting internally to `adbd` over TCP (e.g. `127.0.0.1:5555` after one-time
 * `adb tcpip 5555` over USB, or Developer Options -> ADB over Network on supported ROMs)
 * WITHOUT shipping an external `adb` binary and WITHOUT Root:
 *  - Provides `uid=2000 (shell)` execution for `adb shell` commands.
 *  - Can spawn `RootDaemon` as `uid=2000 (shell)` so InputManager `setDisplayId` +
 *    SurfaceControl capture work on HDMI/DeX without Root!
 *  - Also executes non-privileged local `/system/bin/sh` commands and `router` JSON commands.
 */
object AdbBridge {
    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    private const val ADB_VERSION = 0x01000000
    private const val ADB_MAX_DATA = 64 * 1024

    // ASN.1 DigestInfo prefix for SHA-1 (15 bytes) before 20-byte AUTH_TOKEN
    private val SHA1_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
    )

    data class ExecResult(
        val ok: Boolean,
        val mode: String,
        val exitCode: Int,
        val output: String,
        val err: String,
        val elapsedMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("mode", mode)
            .put("exit", exitCode)
            .put("output", output)
            .put("err", err)
            .put("elapsed_ms", elapsedMs)
    }

    data class CustomCmd(
        val id: String,
        val name: String,
        val mode: String, // "adb" | "shell" | "router"
        val command: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("mode", mode)
            .put("command", command)
    }

    private class StreamState(val localId: Int) {
        @Volatile var remoteId = 0
        @Volatile var closed = false
        val openLatch = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)
        val outBuf = ByteArrayOutputStream()
    }

    @Volatile var connected = false
        private set
    @Volatile var deviceBanner = ""
        private set
    @Volatile var lastError = ""
        private set
    @Volatile var lastEndpoint = ""
        private set

    private var appCtx: Context? = null
    private val connLock = Any()
    private val writeLock = Any()
    private val streamSeq = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, StreamState>()

    private var sock: Socket? = null
    private var rawOut: OutputStream? = null
    private var maxPayload = ADB_MAX_DATA
    private var connectLatch: CountDownLatch? = null
    private var cachedKeyPair: KeyPair? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    // ------------------------------------------------------------------ RSA key & wire pubkey
    @Synchronized
    private fun getOrCreateKeys(ctx: Context): KeyPair {
        cachedKeyPair?.let { return it }
        val dir = ctx.filesDir
        val privF = File(dir, "adb_rsa_priv.pk8")
        val pubF = File(dir, "adb_rsa_pub.x509")
        if (privF.isFile && pubF.isFile) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privF.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubF.readBytes()))
                val kp = KeyPair(pub, priv)
                cachedKeyPair = kp
                return kp
            } catch (_: Exception) {
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        try {
            privF.writeBytes(kp.private.encoded)
            pubF.writeBytes(kp.public.encoded)
        } catch (_: Exception) {
        }
        cachedKeyPair = kp
        return kp
    }

    private fun bigIntToFixedLE(v: BigInteger, size: Int): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(size)
        var outIdx = 0
        for (i in raw.lastIndex downTo 0) {
            if (i == 0 && raw[0] == 0.toByte() && raw.size > 1) continue
            if (outIdx >= size) break
            out[outIdx++] = raw[i]
        }
        return out
    }

    /** Encodes RSA public key into Android's exact 524-byte ADB wire format + Base64. */
    private fun encodeAdbPublicKey(pub: RSAPublicKey): ByteArray {
        val n = pub.modulus
        val e = pub.publicExponent
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).toInt()
        val rr = BigInteger.ONE.shiftLeft(2048 * 2).mod(n)

        val bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(64) // 2048 / 32 = 64 words
        bb.putInt(n0inv)
        bb.put(bigIntToFixedLE(n, 256))
        bb.put(bigIntToFixedLE(rr, 256))
        bb.putInt(e.toInt())

        val b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP)
        return "$b64 localdrop-tv@s8\u0000".toByteArray(Charsets.US_ASCII)
    }

    private fun signToken(priv: RSAPrivateKey, token: ByteArray): ByteArray {
        val digestInfo = ByteArray(SHA1_PREFIX.size + token.size)
        System.arraycopy(SHA1_PREFIX, 0, digestInfo, 0, SHA1_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_PREFIX.size, token.size)
        return try {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, priv)
            cipher.doFinal(digestInfo)
        } catch (_: Exception) {
            // Pure BigInteger PKCS#1 v1.5 type-1 fallback independent of JCA provider
            val k = 256
            val em = ByteArray(k)
            em[0] = 0x00
            em[1] = 0x01
            val psEnd = k - digestInfo.size - 1
            for (i in 2 until psEnd) em[i] = 0xff.toByte()
            em[psEnd] = 0x00
            System.arraycopy(digestInfo, 0, em, psEnd + 1, digestInfo.size)
            val s = BigInteger(1, em).modPow(priv.privateExponent, priv.modulus).toByteArray()
            val out = ByteArray(k)
            val srcOff = if (s.size > k && s[0] == 0.toByte()) 1 else 0
            val copyLen = minOf(k, s.size - srcOff)
            System.arraycopy(s, srcOff, out, k - copyLen, copyLen)
            out
        }
    }

    fun fingerprintHint(): String {
        val ctx = appCtx ?: return ""
        return try {
            val kp = getOrCreateKeys(ctx)
            Util.sha256(Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)).take(12)
        } catch (_: Exception) {
            ""
        }
    }

    // ------------------------------------------------------------------ ADB Packet I/O
    private fun sendPacket(cmd: Int, arg0: Int, arg1: Int, data: ByteArray? = null) {
        val out = rawOut ?: throw IllegalStateException("ADB not open")
        val len = data?.size ?: 0
        var sum = 0
        if (data != null) {
            for (b in data) sum += (b.toInt() and 0xff)
        }
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(cmd)
        hdr.putInt(arg0)
        hdr.putInt(arg1)
        hdr.putInt(len)
        hdr.putInt(sum)
        hdr.putInt(cmd xor -1)
        synchronized(writeLock) {
            out.write(hdr.array())
            if (data != null && len > 0) out.write(data)
            out.flush()
        }
    }

    // ------------------------------------------------------------------ Connection Management
    fun connect(
        host: String = Cfg.adbHost,
        port: Int = Cfg.adbPort,
        timeoutMs: Long = 12_000L,
    ): Pair<Boolean, String> {
        val ctx = appCtx ?: return false to "ctx_null"
        val cleanHost = host.trim().ifEmpty { "127.0.0.1" }
        val cleanPort = port.coerceIn(1, 65535)
        val target = "$cleanHost:$cleanPort"
        if (connected && lastEndpoint == target && sock?.isClosed == false) {
            return true to deviceBanner
        }
        synchronized(connLock) {
            if (connected && lastEndpoint == target && sock?.isClosed == false) {
                return true to deviceBanner
            }
            disconnectInternal()
            val kp = getOrCreateKeys(ctx)
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(cleanHost, cleanPort), 3500)
                s.soTimeout = 0
                sock = s
                rawOut = s.getOutputStream()
                lastEndpoint = target
                val latch = CountDownLatch(1)
                connectLatch = latch

                thread(isDaemon = true, name = "adb-reader") {
                    readLoop(s, kp, latch)
                }

                sendPacket(A_CNXN, ADB_VERSION, ADB_MAX_DATA, "host::\u0000".toByteArray(Charsets.US_ASCII))
                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    if (lastError.isEmpty()) lastError = "ADB auth timed out on $target (check USB debugging prompt on phone)"
                    disconnectInternal()
                    return false to lastError
                }
                if (!connected) {
                    val err = lastError.ifEmpty { "ADB rejected on $target" }
                    disconnectInternal()
                    return false to err
                }
                BlackBox.record("STATE", "ADB", "Connected ADB over TCP", "endpoint" to target, "banner" to deviceBanner)
                return true to deviceBanner
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                lastError = if (msg.contains("ECONNREFUSED", true)) {
                    "ADB port $target closed — enable once via USB: adb tcpip $cleanPort"
                } else {
                    "ADB connect $target failed: $msg"
                }
                disconnectInternal()
                return false to lastError
            }
        }
    }

    private fun readLoop(s: Socket, kp: KeyPair, authLatch: CountDownLatch) {
        var sentPubKey = false
        try {
            val dis = DataInputStream(BufferedInputStream(s.getInputStream(), 32 * 1024))
            val hdr = ByteArray(24)
            while (sock === s && !s.isClosed) {
                dis.readFully(hdr)
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val cmd = bb.int
                val arg0 = bb.int
                val arg1 = bb.int
                val len = bb.int
                bb.int // crc
                bb.int // magic
                val payload = if (len > 0) {
                    if (len > 4 * 1024 * 1024) throw IllegalStateException("Oversized ADB packet $len")
                    ByteArray(len).also { dis.readFully(it) }
                } else ByteArray(0)

                when (cmd) {
                    A_AUTH -> {
                        if (arg0 == AUTH_TOKEN) {
                            if (!sentPubKey) {
                                // First token: always sign with private key; if untrusted, Android sends another AUTH_TOKEN
                                val sig = signToken(kp.private as RSAPrivateKey, payload)
                                sendPacket(A_AUTH, AUTH_SIGNATURE, 0, sig)
                                sentPubKey = true
                            } else {
                                // Signature didn't authenticate -> push RSA public key so user can approve dialog
                                val pubWire = encodeAdbPublicKey(kp.public as RSAPublicKey)
                                sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pubWire)
                                BlackBox.record("I", "ADB", "Sent RSA pubkey to adbd (awaiting user Allow prompt)")
                            }
                        }
                    }
                    A_CNXN -> {
                        maxPayload = arg1.coerceIn(4096, 256 * 1024)
                        deviceBanner = String(payload, Charsets.UTF_8).trimEnd('\u0000')
                        connected = true
                        lastError = ""
                        authLatch.countDown()
                    }
                    A_OKAY -> {
                        val st = streams[arg1] ?: continue
                        if (st.remoteId == 0) {
                            st.remoteId = arg0
                            st.openLatch.countDown()
                        }
                    }
                    A_WRTE -> {
                        val st = streams[arg1]
                        if (st != null) {
                            synchronized(st.outBuf) {
                                if (st.outBuf.size() < 512 * 1024) st.outBuf.write(payload)
                            }
                            try {
                                sendPacket(A_OKAY, st.localId, arg0)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    A_CLSE -> {
                        val st = streams.remove(arg1)
                        if (st != null) {
                            st.closed = true
                            st.openLatch.countDown()
                            st.closeLatch.countDown()
                            if (st.remoteId != 0) {
                                try {
                                    sendPacket(A_CLSE, st.localId, st.remoteId)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (sock === s && !connected && lastError.isEmpty()) {
                lastError = "ADB handshake interrupted: ${e.message ?: "closed"}"
            }
        } finally {
            connected = false
            authLatch.countDown()
            for ((_, st) in streams) {
                st.closed = true
                st.openLatch.countDown()
                st.closeLatch.countDown()
            }
            streams.clear()
        }
    }

    fun disconnect() {
        synchronized(connLock) {
            disconnectInternal()
        }
    }

    private fun disconnectInternal() {
        connected = false
        deviceBanner = ""
        try { sock?.close() } catch (_: Exception) {}
        sock = null
        rawOut = null
        for ((_, st) in streams) {
            st.closed = true
            st.openLatch.countDown()
            st.closeLatch.countDown()
        }
        streams.clear()
    }

    // ------------------------------------------------------------------ Shell Execution
    fun execAdbShell(command: String, timeoutMs: Long = 10_000L): ExecResult {
        val t0 = System.currentTimeMillis()
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return ExecResult(false, "adb", -1, "", "Empty command", 0)
        if (!connected) {
            val (ok, err) = connect()
            if (!ok) return ExecResult(false, "adb", -1, "", err, System.currentTimeMillis() - t0)
        }
        val lid = streamSeq.incrementAndGet()
        val st = StreamState(lid)
        streams[lid] = st
        return try {
            val dest = "shell:$trimmed\u0000".toByteArray(Charsets.UTF_8)
            sendPacket(A_OPEN, lid, 0, dest)
            if (!st.openLatch.await(4000, TimeUnit.MILLISECONDS) || st.remoteId == 0) {
                streams.remove(lid)
                return ExecResult(false, "adb", -1, "", "ADB stream open timed out", System.currentTimeMillis() - t0)
            }
            val finished = st.closeLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val txt = synchronized(st.outBuf) { st.outBuf.toString("UTF-8") }.trimEnd()
            if (!finished) {
                streams.remove(lid)
                try { sendPacket(A_CLSE, lid, st.remoteId) } catch (_: Exception) {}
                ExecResult(true, "adb", 0, txt + if (txt.isNotEmpty()) "\n[timeout ${timeoutMs}ms]" else "[timeout ${timeoutMs}ms]", "", System.currentTimeMillis() - t0)
            } else {
                ExecResult(true, "adb", 0, txt, "", System.currentTimeMillis() - t0)
            }
        } catch (e: Exception) {
            streams.remove(lid)
            connected = false
            ExecResult(false, "adb", -1, "", "ADB exec failed: ${e.message}", System.currentTimeMillis() - t0)
        }
    }

    /** Non-privileged local shell execution inside the app sandbox (works without Root or ADB TCP). */
    fun execLocalShell(command: String, timeoutMs: Long = 8_000L): ExecResult {
        val t0 = System.currentTimeMillis()
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return ExecResult(false, "shell", -1, "", "Empty command", 0)
        return try {
            val p = ProcessBuilder("/system/bin/sh", "-c", trimmed)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = thread(isDaemon = true) {
                try {
                    p.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                        val buf = CharArray(2048)
                        while (out.length < 256 * 1024) {
                            val n = br.read(buf)
                            if (n < 0) break
                            out.appendRange(buf, 0, n)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            val done = if (android.os.Build.VERSION.SDK_INT >= 26) {
                p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                reader.join(timeoutMs)
                true
            }
            if (!done) {
                p.destroy()
                return ExecResult(false, "shell", -1, out.toString().trim(), "Timeout after ${timeoutMs}ms", System.currentTimeMillis() - t0)
            }
            reader.join(1000)
            val code = try { p.exitValue() } catch (_: Exception) { 0 }
            ExecResult(code == 0, "shell", code, out.toString().trim(), "", System.currentTimeMillis() - t0)
        } catch (e: Exception) {
            ExecResult(false, "shell", -1, "", e.message ?: "sh failed", System.currentTimeMillis() - t0)
        }
    }

    /** Spawns RootDaemon over internal ADB TCP (`uid=2000 shell`) connecting back to [ctrlPort]. */
    fun spawnPrivilegedDaemon(apkPath: String, ctrlPort: Int, token: String): Pair<Boolean, String> {
        if (!connected) {
            val (ok, err) = connect()
            if (!ok) return false to err
        }
        val safeApk = apkPath.replace("'", "'\\''")
        val cmd = "trap '' HUP; CLASSPATH='$safeApk' /system/bin/app_process /system/bin --nice-name=localdrop-priv " +
            "com.localdrop.tv.RootDaemon --connect=$ctrlPort --token=$token </dev/null >/dev/null 2>&1 &"
        val res = execAdbShell(cmd, timeoutMs = 4000L)
        return if (res.ok) true to res.output else false to res.err
    }

    /** Uses ADB `uid=2000` shell privilege to enable LocalDrop's AccessibilityService automatically! */
    fun enableAccessibilityViaAdb(): ExecResult {
        val ctx = appCtx ?: return ExecResult(false, "adb", -1, "", "ctx_null", 0)
        val svc = "${ctx.packageName}/${InputService::class.java.name}"
        val cur = execAdbShell("settings get secure enabled_accessibility_services", 5000L)
        if (!cur.ok) return cur
        val existing = cur.output.trim().let { if (it == "null") "" else it }
        val list = existing.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (svc !in list) list.add(svc)
        val joined = list.joinToString(":")
        val setRes = execAdbShell("settings put secure enabled_accessibility_services '$joined' && settings put secure accessibility_enabled 1", 5000L)
        if (setRes.ok) {
            BlackBox.record("I", "ADB", "Enabled AccessibilityService via ADB", "svc" to svc)
        }
        return setRes
    }

    fun executeAny(ctx: Context, mode: String, command: String): ExecResult {
        val m = mode.lowercase().trim()
        return when (m) {
            "router", "studio" -> {
                val t0 = System.currentTimeMillis()
                try {
                    val obj = if (command.trim().startsWith("{")) JSONObject(command) else JSONObject().put("action", command.trim())
                    val act = obj.optString("action", command.trim())
                    val res = CommandRouter.onCommand(ctx, act, obj)
                    ExecResult(res.ok, "router", if (res.ok) 0 else 1, res.payload.toString(2), "", System.currentTimeMillis() - t0)
                } catch (e: Exception) {
                    ExecResult(false, "router", -1, "", "Router error: ${e.message}", System.currentTimeMillis() - t0)
                }
            }
            "shell", "local" -> execLocalShell(command)
            else -> execAdbShell(command)
        }
    }

    // ------------------------------------------------------------------ Saved Custom Commands
    fun defaultCommands(): List<CustomCmd> = listOf(
        CustomCmd("c_disp", "فحص الشاشات (DeX / HDMI)", "adb", "dumpsys display | grep -E 'mDisplayId=|DisplayDeviceInfo'"),
        CustomCmd("c_acc", "تفعيل إمكانية الوصول (ADB)", "adb", "settings put secure enabled_accessibility_services com.localdrop.tv/com.localdrop.tv.InputService && settings put secure accessibility_enabled 1"),
        CustomCmd("c_awake", "إبقاء الشاشة يقظة بالشحن", "adb", "settings put global stay_on_while_plugged_in 3"),
        CustomCmd("c_hdmi_res", "فحص دقة الشاشة الحالية", "adb", "wm size && wm density"),
        CustomCmd("c_switch_d", "تبديل شاشة التحكم (Phone ↔ DeX)", "router", "{\"action\":\"switch_display\"}"),
        CustomCmd("c_net", "فحص الشبكة والمنفذ", "shell", "ip -4 addr show wlan0"),
    )

    fun listCustomCommands(): List<CustomCmd> {
        val raw = Cfg.customCommands
        if (raw.isBlank() || raw == "[]") {
            val defs = defaultCommands()
            saveAllCustomCommands(defs)
            return defs
        }
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<CustomCmd>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "cmd_$i")
                val name = o.optString("name", "").trim()
                val cmd = o.optString("command", "").trim()
                if (name.isNotEmpty() && cmd.isNotEmpty()) {
                    out.add(CustomCmd(id, name, o.optString("mode", "adb"), cmd))
                }
            }
            out
        } catch (_: Exception) {
            defaultCommands()
        }
    }

    fun listCustomCommandsJson(): JSONArray {
        val a = JSONArray()
        for (c in listCustomCommands()) a.put(c.toJson())
        return a
    }

    private fun saveAllCustomCommands(list: List<CustomCmd>) {
        val a = JSONArray()
        for (c in list) a.put(c.toJson())
        Cfg.customCommands = a.toString()
    }

    fun addOrUpdateCustomCommand(id: String, name: String, mode: String, command: String): CustomCmd? {
        val cleanName = name.trim().take(60)
        val cleanCmd = command.trim().take(1500)
        if (cleanName.isEmpty() || cleanCmd.isEmpty()) return null
        val cleanMode = when (mode.lowercase()) {
            "shell", "local" -> "shell"
            "router", "studio" -> "router"
            else -> "adb"
        }
        val cid = id.trim().ifEmpty { "c_${System.currentTimeMillis()}" }
        val list = listCustomCommands().toMutableList()
        val idx = list.indexOfFirst { it.id == cid }
        val item = CustomCmd(cid, cleanName, cleanMode, cleanCmd)
        if (idx >= 0) list[idx] = item else list.add(0, item)
        saveAllCustomCommands(list)
        return item
    }

    fun deleteCustomCommand(id: String): Boolean {
        val list = listCustomCommands().filter { it.id != id }
        saveAllCustomCommands(list)
        return true
    }

    fun resetDefaultCommands(): List<CustomCmd> {
        val defs = defaultCommands()
        saveAllCustomCommands(defs)
        return defs
    }
}
