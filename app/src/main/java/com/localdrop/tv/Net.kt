package com.localdrop.tv

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Another LocalDrop server on the network (Android phone/TV or Windows PC). */
class Host(
    val ip: String,
    val port: Int,
    var name: String,
    var platform: String,     // "android" | "windows"
    var screen: Boolean,
    var input: Boolean,
    var auth: Boolean,
    var mdns: String,
    var h264: Boolean,
    var sw: Int,
    var sh: Int,
) {
    val key: String get() = "$ip:$port"
    val base: String get() = "http://$ip:$port"
    var online = true

    fun toJson(): JSONObject = JSONObject().put("ip", ip).put("port", port).put("name", name).put("platform", platform)

    companion object {
        fun fromPing(ip: String, port: Int, j: JSONObject) = Host(
            ip, port,
            j.optString("name", ip),
            j.optString("platform", "windows"),
            j.optBoolean("screen", j.optString("platform") != "android"),
            j.optBoolean("input", j.optString("platform") != "android"),
            j.optBoolean("auth", false),
            j.optString("mdns", ""),
            j.optBoolean("h264", false),
            j.optInt("sw", 0),
            j.optInt("sh", 0),
        )
    }
}

object Net {
    class Resp(val code: Int, val body: String) {
        val json: JSONObject get() = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
        val ok: Boolean get() = code in 200..299
    }

    private fun open(h: Host, path: String, method: String, timeout: Int = 5000): HttpURLConnection {
        val c = URL(h.base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.useCaches = false
        c.setRequestProperty("X-Jisr", "1")
        c.setRequestProperty("X-Cid", Cfg.cid)
        c.setRequestProperty("X-Dkey", Cfg.dkey)
        c.setRequestProperty("X-Auth", Cfg.token(h.key))
        c.setRequestProperty("X-Name", URLEncoder.encode(Cfg.name, "UTF-8"))
        c.setRequestProperty("X-Type", "android")
        return c
    }

    private fun readAll(s: InputStream?): String {
        if (s == null) return ""
        val b = ByteArrayOutputStream()
        s.use { it.copyTo(b) }
        return b.toString("UTF-8")
    }

    fun request(h: Host, path: String, method: String = "GET", body: JSONObject? = null, timeout: Int = 5000): Resp {
        val c = open(h, path, method, timeout)
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val txt = readAll(if (code >= 400) c.errorStream else c.inputStream)
            return Resp(code, txt)
        } finally {
            c.disconnect()
        }
    }

    fun ping(ip: String, port: Int, timeout: Int = 900): Host? {
        return try {
            val c = URL("http://$ip:$port/api/ping").openConnection() as HttpURLConnection
            c.connectTimeout = timeout
            c.readTimeout = timeout
            val code = c.responseCode
            if (code != 200) return null
            val j = JSONObject(readAll(c.inputStream))
            c.disconnect()
            if (j.optString("app") != "localdrop") return null
            Host.fromPing(ip, port, j)
        } catch (_: Exception) {
            null
        }
    }

    /** true = access granted (no password, or a valid saved token). */
    fun checkAccess(h: Host): Boolean = try {
        request(h, "/api/info", timeout = 4000).code != 401
    } catch (_: Exception) {
        false
    }

    fun login(h: Host, password: String): Boolean {
        return try {
            val r = request(h, "/api/auth/login", "POST", JSONObject().put("password", password))
            val j = r.json
            if (r.ok && j.optBoolean("ok")) {
                Cfg.setToken(h.key, j.optString("token", ""))
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    fun sendText(h: Host, text: String): Boolean = try {
        request(h, "/api/message", "POST", JSONObject().put("text", text).put("recipient_cid", "all")).ok
    } catch (_: Exception) {
        false
    }

    fun sendClipboard(h: Host, text: String, pasteNow: Boolean): Boolean = try {
        request(h, "/api/clipboard", "POST", JSONObject().put("text", text).put("paste_now", pasteNow)).ok
    } catch (_: Exception) {
        false
    }

    fun nameOf(ctx: Context, uri: Uri): Pair<String, Long> {
        if (uri.scheme == "file") {
            val f = uri.path?.let { java.io.File(it) }
            if (f != null) return f.name to f.length()
        }
        var name = "file"
        var size = -1L
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni) ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {
        }
        if (name == "file") uri.lastPathSegment?.let { name = it.substringAfterLast('/') }
        return name to size
    }

    /** Uploads one file; progress(sent, total). Returns the name the server saved it as, or null. */
    fun upload(ctx: Context, h: Host, uri: Uri, progress: (Long, Long) -> Unit): String? {
        val (name, size0) = nameOf(ctx, uri)
        var size = size0
        if (size < 0) {
            // unknown size: count it first (needed for Content-Length)
            size = 0
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                val b = ByteArray(256 * 1024)
                while (true) {
                    val k = s.read(b)
                    if (k < 0) break
                    size += k
                }
            }
        }
        val c = open(h, "/api/upload?name=" + URLEncoder.encode(name, "UTF-8") + "&recipient=host", "POST", 15000)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(size)
            val ins = ctx.contentResolver.openInputStream(uri) ?: return null
            ins.use { s ->
                c.outputStream.use { o: OutputStream ->
                    val b = ByteArray(256 * 1024)
                    var sent = 0L
                    var lastReport = 0L
                    while (true) {
                        val k = s.read(b)
                        if (k < 0) break
                        o.write(b, 0, k)
                        sent += k
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 150) {
                            lastReport = now
                            progress(sent, size)
                        }
                    }
                    progress(sent, size)
                }
            }
            val code = c.responseCode
            val txt = readAll(if (code >= 400) c.errorStream else c.inputStream)
            if (code != 200) return null
            val saved = try { JSONObject(txt).optString("name", name) } catch (_: Exception) { name }
            Db.addSentFile(saved, size, h.name, h.ip)
            return saved
        } finally {
            c.disconnect()
        }
    }

    /** Looks for LocalDrop servers via instant UDP beacon probes + /24 subnet HTTP sweep. */
    fun scan(port: Int, found: (Host) -> Unit) {
        val mine = Util.ips().toSet()
        // 1) Fast UDP probe to DiscoveryBeacon (8764) for instant zero-config detection
        try {
            val probe = "DISCOVER_LOCALDROP".toByteArray(Charsets.UTF_8)
            java.net.DatagramSocket().use { ds ->
                ds.broadcast = true
                ds.soTimeout = 300
                try {
                    ds.send(java.net.DatagramPacket(probe, probe.size, java.net.InetAddress.getByName("255.255.255.255"), DiscoveryBeacon.UDP_PORT))
                } catch (_: Exception) {}
                val ifs = java.net.NetworkInterface.getNetworkInterfaces()
                if (ifs != null) {
                    for (ni in java.util.Collections.list(ifs)) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) {
                            val bc = ia.broadcast ?: continue
                            try { ds.send(java.net.DatagramPacket(probe, probe.size, bc, DiscoveryBeacon.UDP_PORT)) } catch (_: Exception) {}
                        }
                    }
                }
                val deadline = System.currentTimeMillis() + 1400L
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val p = java.net.DatagramPacket(buf, buf.size)
                        ds.receive(p)
                        val txt = String(p.data, 0, p.length, Charsets.UTF_8)
                        val j = JSONObject(txt)
                        if (j.optString("app") == "localdrop") {
                            val hostIp = j.optString("ip", p.address?.hostAddress ?: "").ifEmpty { p.address?.hostAddress ?: "" }
                            val hostPort = j.optInt("port", port)
                            if (hostIp.isNotEmpty() && hostIp !in mine) {
                                found(Host.fromPing(hostIp, hostPort, j))
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2) Full /24 HTTP sweep fallback across local interfaces
        val subnets = Util.ips().map { it.substringBeforeLast('.') }.distinct()
        val pool = Executors.newFixedThreadPool(48)
        for (sn in subnets) {
            for (i in 1..254) {
                val ip = "$sn.$i"
                if (ip in mine) continue
                pool.execute { ping(ip, port, 700)?.let(found) }
            }
        }
        pool.shutdown()
        pool.awaitTermination(15, TimeUnit.SECONDS)
    }

    fun loadSaved(): List<Host> {
        val out = ArrayList<Host>()
        try {
            val a = JSONArray(Cfg.savedHosts)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Host(o.getString("ip"), o.optInt("port", Cfg.PORT), o.optString("name", o.getString("ip")),
                    o.optString("platform", "android"), false, false, false, "", false, 0, 0).also { it.online = false })
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun remember(h: Host) {
        val list = loadSaved().filter { it.key != h.key }.toMutableList()
        list.add(0, h)
        val a = JSONArray()
        for (x in list.take(20)) a.put(x.toJson())
        Cfg.savedHosts = a.toString()
    }

    fun forget(h: Host) {
        val a = JSONArray()
        for (x in loadSaved()) if (x.key != h.key) a.put(x.toJson())
        Cfg.savedHosts = a.toString()
    }
}

/** WebSocket client (RFC 6455) on a plain socket. Callbacks run on the reader thread. */
class WsClient(
    private val host: Host,
    private val path: String,
    private val onText: (String) -> Unit,
    private val onBinary: (ByteArray) -> Unit,
    private val onClose: () -> Unit,
) {
    @Volatile private var sock: Socket? = null
    @Volatile var open = false
        private set
    private val wlock = Any()
    private val rnd = SecureRandom()

    fun connect() {
        Thread({ run() }, "ws-client").also { it.isDaemon = true }.start()
    }

    private fun run() {
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(java.net.InetSocketAddress(host.ip, host.port), 5000)
            s.soTimeout = 0
            try {
                s.receiveBufferSize = 512 * 1024
            } catch (_: Exception) {
            }
            sock = s
            val keyBytes = ByteArray(16)
            rnd.nextBytes(keyBytes)
            val key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP)
            val req = "GET $path HTTP/1.1\r\nHost: ${host.ip}:${host.port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nX-Jisr: 1\r\nX-Cid: ${Cfg.cid}\r\nX-Dkey: ${Cfg.dkey}\r\n" +
                "X-Auth: ${Cfg.token(host.key)}\r\n\r\n"
            val out = s.getOutputStream()
            out.write(req.toByteArray(Charsets.UTF_8))
            out.flush()
            val ins = java.io.BufferedInputStream(s.getInputStream(), 256 * 1024)
            val status = Http.readLine(ins) ?: throw java.io.EOFException()
            while (true) {
                val l = Http.readLine(ins) ?: throw java.io.EOFException()
                if (l.isEmpty()) break
            }
            if (!status.contains(" 101")) throw java.io.IOException(status)
            open = true
            while (true) {
                val f = Ws.read(ins) ?: break
                when (f.op) {
                    0x1 -> onText(f.text)
                    0x2 -> onBinary(f.data)
                    0x8 -> break
                    0x9 -> sendFrame(f.data, 0xA)
                }
            }
        } catch (_: Exception) {
        } finally {
            open = false
            close()
            onClose()
        }
    }

    private fun sendFrame(payload: ByteArray, op: Int): Boolean {
        val s = sock ?: return false
        return try {
            synchronized(wlock) {
                val n = payload.size
                val hdr = ByteArrayOutputStream(14)
                hdr.write(0x80 or op)
                when {
                    n < 126 -> hdr.write(0x80 or n)
                    n < 65536 -> {
                        hdr.write(0x80 or 126)
                        hdr.write(n shr 8)
                        hdr.write(n and 0xff)
                    }
                    else -> {
                        hdr.write(0x80 or 127)
                        for (i in 7 downTo 0) hdr.write(((n.toLong() shr (8 * i)) and 0xff).toInt())
                    }
                }
                val mask = ByteArray(4)
                rnd.nextBytes(mask)
                hdr.write(mask)
                val body = ByteArray(n)
                for (i in 0 until n) body[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                val o = s.getOutputStream()
                o.write(hdr.toByteArray())
                o.write(body)
                o.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun send(text: String): Boolean = open && sendFrame(text.toByteArray(Charsets.UTF_8), 0x1)

    fun close() {
        open = false
        try {
            sock?.close()
        } catch (_: Exception) {
        }
        sock = null
    }
}
