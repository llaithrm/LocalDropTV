package com.localdrop.tv

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import android.util.Base64
import java.security.MessageDigest
import org.json.JSONObject
import kotlin.concurrent.thread

/** One HTTP request. The connection is closed after the answer (simple and enough for LAN). */
class Req(
    val sock: Socket,
    val ins: InputStream,
    val out: OutputStream,
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val ip: String,
) {
    fun q(k: String, d: String = ""): String = query[k] ?: d
    fun h(k: String): String = headers[k.lowercase()] ?: ""
    val isLocal: Boolean get() = ip == "127.0.0.1" || ip == "::1" || ip.startsWith("::ffff:127.")
    val contentLength: Long get() = h("content-length").trim().toLongOrNull() ?: 0L

    fun body(limit: Int = 1 shl 20): ByteArray {
        val n = contentLength
        if (n > limit) throw IllegalArgumentException("too large")
        return Http.readN(ins, n.toInt())
    }

    fun json(): JSONObject = try {
        JSONObject(String(body(), Charsets.UTF_8))
    } catch (_: Exception) {
        JSONObject()
    }
}

class HttpServer(
    private val initialPort: Int,
    private val autoIncrement: Boolean = true,
    private val onBound: ((Int) -> Unit)? = null,
    private val handler: (Req) -> Unit,
) {
    @Volatile private var ss: ServerSocket? = null
    @Volatile var running = false
        private set
    @Volatile var error: String = ""
        private set
    @Volatile var boundPort: Int = initialPort
        private set

    fun start() {
        if (running) return
        running = true
        thread(name = "http-accept", isDaemon = true) {
            try {
                var s: ServerSocket? = null
                var p = initialPort.coerceIn(1024, 65535)
                var lastEx: Exception? = null
                val maxTries = if (autoIncrement) 20 else 1
                for (attempt in 0 until maxTries) {
                    val tryPort = ((p + attempt - 1024) % (65535 - 1024)) + 1024
                    try {
                        val cand = ServerSocket()
                        cand.reuseAddress = true
                        cand.bind(InetSocketAddress(tryPort), 64)
                        s = cand
                        boundPort = tryPort
                        Cfg.activePort = tryPort
                        if (attempt > 0) {
                            Cfg.lastError = "Port $initialPort busy, bound to $tryPort"
                        }
                        onBound?.invoke(tryPort)
                        break
                    } catch (e: Exception) {
                        lastEx = e
                    }
                }
                if (s == null) throw (lastEx ?: IllegalStateException("Bind failed"))
                ss = s
                error = ""
                while (running) {
                    val c = s.accept()
                    thread(isDaemon = true) { serve(c) }
                }
            } catch (e: Exception) {
                if (running) {
                    error = e.toString()
                    Cfg.lastError = "HTTP server: ${e.message ?: e}"
                }
            } finally {
                running = false
            }
        }
    }

    fun stop() {
        running = false
        try {
            ss?.close()
        } catch (_: Exception) {
        }
        ss = null
    }

    private fun serve(c: Socket) {
        try {
            c.tcpNoDelay = true
            c.soTimeout = 30000
            val ins = BufferedInputStream(c.getInputStream(), 65536)
            val out = BufferedOutputStream(c.getOutputStream(), 65536)
            val line = Http.readLine(ins) ?: return
            val parts = line.split(" ")
            if (parts.size < 2) return
            val headers = HashMap<String, String>()
            while (true) {
                val h = Http.readLine(ins) ?: return
                if (h.isEmpty()) break
                val i = h.indexOf(':')
                if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
                if (headers.size > 100) return
            }
            val target = parts[1]
            val qi = target.indexOf('?')
            val rawPath = if (qi >= 0) target.substring(0, qi) else target
            val query = HashMap<String, String>()
            if (qi >= 0) {
                for (kv in target.substring(qi + 1).split("&")) {
                    if (kv.isEmpty()) continue
                    val e = kv.indexOf('=')
                    val k = Http.dec(if (e >= 0) kv.substring(0, e) else kv)
                    val v = if (e >= 0) Http.dec(kv.substring(e + 1)) else ""
                    if (!query.containsKey(k)) query[k] = v
                }
            }
            val path = Http.decPath(rawPath)
            val ip = c.inetAddress?.hostAddress ?: ""
            handler(Req(c, ins, out, parts[0].uppercase(), path, query, headers, ip))
            out.flush()
        } catch (_: Exception) {
        } finally {
            try {
                c.close()
            } catch (_: Exception) {
            }
        }
    }
}

object Http {
    fun readLine(ins: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = ins.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16384) throw IllegalArgumentException("line too long")
        }
        return buf.toString("ISO-8859-1")
    }

    fun readN(ins: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return b
    }

    fun dec(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    /** Like dec() but a '+' in a path stays a '+'. */
    fun decPath(s: String): String = dec(s.replace("+", "%2B"))

    private fun reason(code: Int): String = when (code) {
        101 -> "Switching Protocols"
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        410 -> "Gone"
        411 -> "Length Required"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "OK"
    }

    fun head(r: Req, code: Int, type: String?, len: Long, extra: Map<String, String> = emptyMap()) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        if (type != null) sb.append("Content-Type: ").append(type).append("\r\n")
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n")
        sb.append("Connection: close\r\n")
        if (!extra.containsKey("Cache-Control")) sb.append("Cache-Control: no-store\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        r.out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    fun bytes(r: Req, code: Int, body: ByteArray, type: String, extra: Map<String, String> = emptyMap()) {
        head(r, code, type, body.size.toLong(), extra)
        if (r.method != "HEAD") r.out.write(body)
        r.out.flush()
    }

    fun json(r: Req, obj: Any, code: Int = 200, cors: Boolean = false) {
        val extra = if (cors) mapOf("Access-Control-Allow-Origin" to "*") else emptyMap()
        bytes(r, code, obj.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", extra)
    }

    fun err(r: Req, code: Int, msg: String) = json(r, JSONObject().put("error", msg), code)
}

/** Minimal RFC 6455 WebSocket (server side). */
object Ws {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    class Frame(val op: Int, val data: ByteArray) {
        val text: String get() = String(data, Charsets.UTF_8)
    }

    fun accept(r: Req): Boolean {
        val key = r.h("sec-websocket-key").trim()
        if (!r.h("upgrade").contains("websocket", true) || key.isEmpty()) {
            Http.err(r, 400, "websocket upgrade required")
            return false
        }
        val sha = MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII))
        val acc = Base64.encodeToString(sha, Base64.NO_WRAP)
        val h = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $acc\r\n\r\n"
        r.out.write(h.toByteArray(Charsets.US_ASCII))
        r.out.flush()
        r.sock.soTimeout = 0
        return true
    }

    /** null = connection closed. */
    fun read(ins: InputStream): Frame? {
        val b0 = ins.read()
        if (b0 < 0) return null
        val b1 = ins.read()
        if (b1 < 0) return null
        val op = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val e = Http.readN(ins, 2)
            len = (((e[0].toInt() and 0xff) shl 8) or (e[1].toInt() and 0xff)).toLong()
        } else if (len == 127L) {
            val e = Http.readN(ins, 8)
            len = 0
            for (x in e) len = (len shl 8) or (x.toLong() and 0xff)
        }
        if (len < 0 || len > (16 shl 20)) return null
        val mask = if (masked) Http.readN(ins, 4) else null
        val data = Http.readN(ins, len.toInt())
        if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        return Frame(op, data)
    }

    /** Caller must serialise writers on the same socket. */
    fun send(out: OutputStream, payload: ByteArray, op: Int = 1) {
        val n = payload.size
        val h: ByteArray = when {
            n < 126 -> byteArrayOf((0x80 or op).toByte(), n.toByte())
            n < 65536 -> byteArrayOf((0x80 or op).toByte(), 126, (n shr 8).toByte(), n.toByte())
            else -> {
                val a = ByteArray(10)
                a[0] = (0x80 or op).toByte()
                a[1] = 127
                for (i in 0 until 8) a[9 - i] = (n.toLong() shr (8 * i)).toByte()
                a
            }
        }
        out.write(h)
        out.write(payload)
        out.flush()
    }
}
