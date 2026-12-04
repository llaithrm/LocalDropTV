package com.localdrop.tv

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import kotlin.concurrent.thread

/**
 * LAN Self-Discovery UDP Responder & Beacon (UDP port 8764).
 * Makes the S8+ announce itself continuously on the local Wi-Fi/Hotspot network and answer
 * instant UDP discovery probes so controllers and Finder tools locate it regardless of DHCP IP changes.
 */
object DiscoveryBeacon {
    const val UDP_PORT = 8764
    private const val PROBE_MAGIC = "DISCOVER_LOCALDROP"

    @Volatile private var running = false
    private var sock: DatagramSocket? = null

    fun announceJson(): JSONObject {
        val st = DisplayController.state
        return JSONObject()
            .put("app", "localdrop")
            .put("name", Cfg.name)
            .put("ip", Util.ip())
            .put("port", Cfg.activePort)
            .put("mdns", Cfg.mdnsHost())
            .put("cid", Cfg.cid)
            .put("mode", st.mode)
            .put("display", st.displayId)
            .put("platform", "android")
            .put("ver", Cfg.VERSION)
            .put("screen", Screen.running)
            .put("input", Input.available)
            .put("auth", Cfg.password.isNotEmpty())
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        thread(isDaemon = true, name = "udp-beacon-rx") {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(java.net.InetSocketAddress(UDP_PORT))
                    soTimeout = 0
                }
                sock = ds
                val buf = ByteArray(1024)
                while (running && !ds.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    if (msg.startsWith(PROBE_MAGIC)) {
                        val payload = announceJson().toString().toByteArray(Charsets.UTF_8)
                        val reply = DatagramPacket(payload, payload.size, pkt.address, pkt.port)
                        try { ds.send(reply) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { ds?.close() } catch (_: Exception) {}
                if (sock === ds) sock = null
            }
        }

        thread(isDaemon = true, name = "udp-beacon-tx") {
            while (running) {
                try {
                    if (Cfg.serverEnabled && ServerService.http?.running == true) {
                        sendBroadcastNow()
                    }
                    Thread.sleep(4000L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun sendBroadcastNow() {
        val data = announceJson().toString().toByteArray(Charsets.UTF_8)
        val targets = HashSet<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
            val ifs = NetworkInterface.getNetworkInterfaces()
            if (ifs != null) {
                for (ni in Collections.list(ifs)) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        ia.broadcast?.let { targets.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (addr in targets) {
                    try {
                        s.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
        sock = null
    }
}
