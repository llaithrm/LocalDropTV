package com.localdrop.tv

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket

/**
 * Tiny mDNS responder: answers "<name>.local" with this phone's IP, so other
 * devices can open http://<name>.local:8765 (same idea as cnc-studio.local on Windows).
 * Best effort: if the port is taken the IP / QR / Finder scan still work.
 */
class Mdns(private val host: String) : Thread("mdns") {
    @Volatile private var sock: MulticastSocket? = null
    @Volatile private var stopped = false
    private val group: InetAddress = InetAddress.getByName("224.0.0.251")

    init {
        isDaemon = true
    }

    fun shutdown() {
        stopped = true
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    override fun run() {
        try {
            val s = MulticastSocket(null as java.net.SocketAddress?)
            s.reuseAddress = true
            s.bind(InetSocketAddress(5353))
            @Suppress("DEPRECATION")
            s.joinGroup(group)
            s.timeToLive = 255
            sock = s
            announce()
            val buf = ByteArray(1500)
            while (!stopped) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                try {
                    handle(p.data.copyOf(p.length), p)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun announce() {
        val ip = Util.ip()
        if (ip == "127.0.0.1") return
        val pkt = answer(0, false, null, ip)
        repeat(2) {
            try {
                sock?.send(DatagramPacket(pkt, pkt.size, group, 5353))
            } catch (_: Exception) {
            }
        }
    }

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

    /** Returns (name, offset after the name). */
    private fun readName(b: ByteArray, start: Int): Pair<String, Int> {
        val labels = ArrayList<String>()
        var o = start
        var end = -1
        var jumps = 0
        while (o < b.size) {
            val l = b[o].toInt() and 0xff
            if (l == 0) {
                o++
                break
            }
            if ((l and 0xC0) == 0xC0) {
                if (end < 0) end = o + 2
                o = ((l and 0x3f) shl 8) or (b[o + 1].toInt() and 0xff)
                if (++jumps > 20) break
                continue
            }
            labels.add(String(b, o + 1, l, Charsets.UTF_8))
            o += 1 + l
        }
        return labels.joinToString(".") to (if (end >= 0) end else o)
    }

    private fun handle(b: ByteArray, from: DatagramPacket) {
        if (b.size < 12) return
        val flags = u16(b, 2)
        if ((flags and 0x8000) != 0) return            // a response, not a question
        val qd = u16(b, 4)
        var o = 12
        for (i in 0 until qd) {
            val (name, after) = readName(b, o)
            if (after + 4 > b.size) return
            val qtype = u16(b, after)
            val qclass = u16(b, after + 2)
            val qEnd = after + 4
            if (name.equals(host, true) && (qtype == 1 || qtype == 255)) {
                val ip = Util.ip()
                if (ip == "127.0.0.1") return
                val legacy = from.port != 5353
                val unicast = legacy || (qclass and 0x8000) != 0
                val pkt = if (legacy) answer(u16(b, 0), true, b.copyOfRange(12, qEnd), ip) else answer(0, false, null, ip)
                val dst = if (unicast) DatagramPacket(pkt, pkt.size, from.address, from.port) else DatagramPacket(pkt, pkt.size, group, 5353)
                sock?.send(dst)
                return
            }
            o = qEnd
        }
    }

    private fun answer(id: Int, legacy: Boolean, question: ByteArray?, ip: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun w16(v: Int) {
            out.write((v shr 8) and 0xff)
            out.write(v and 0xff)
        }
        w16(id)
        w16(0x8400)
        w16(if (question != null) 1 else 0)
        w16(1)
        w16(0)
        w16(0)
        if (question != null) out.write(question)
        for (label in host.split(".")) {
            val lb = label.toByteArray(Charsets.UTF_8)
            out.write(lb.size)
            out.write(lb)
        }
        out.write(0)
        w16(1)                                   // A
        w16(if (legacy) 1 else 0x8001)           // IN (+ cache flush)
        val ttl = if (legacy) 10 else 120
        w16(ttl shr 16)
        w16(ttl and 0xffff)
        w16(4)
        for (part in ip.split(".")) out.write(part.toInt() and 0xff)
        return out.toByteArray()
    }
}
