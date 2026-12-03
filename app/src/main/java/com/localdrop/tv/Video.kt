package com.localdrop.tv

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Hardware H.264 stream of the screen for the native controller (much lighter and
 * faster than JPEG frames). Wire format, one binary WebSocket message per packet:
 *   u8 type=2, u16 width, u16 height, u8 flags (1 = codec config, 2 = key frame), then the
 *   H.264 Annex-B bytes. Little-endian.
 * If the network falls behind, queued frames are dropped and a new key frame is asked for,
 * so the delay never piles up.
 */
class H264Session(
    private val send: (ByteArray) -> Unit,
    @Volatile var maxW: Int,
    @Volatile var bitrate: Int,
    private val fps: Int,
) {
    @Volatile var alive = true
    @Volatile private var keyRequest = false
    @Volatile private var restart = false

    private class Pkt(val data: ByteArray, val config: Boolean, val key: Boolean)

    private val queue = LinkedBlockingDeque<Pkt>()
    @Volatile private var waitKey = false

    fun requestKey() {
        keyRequest = true
    }

    fun changeWidth(w: Int) {
        val nw = w.coerceIn(480, 1920)
        if (nw != maxW) {
            maxW = nw
            restart = true
        }
    }

    fun changeBitrate(b: Int) {
        bitrate = b.coerceIn(1_000_000, 20_000_000)
        restart = true
    }

    private fun enqueue(p: Pkt) {
        if (p.config) {
            queue.add(p)
            return
        }
        if (waitKey) {
            if (!p.key) return
            waitKey = false
        }
        if (queue.size >= 6 && !p.key) {
            // the network is behind: throw the backlog away (but keep codec config) and restart from a key frame
            val keep = queue.filter { it.config }
            queue.clear()
            queue.addAll(keep)
            waitKey = true
            keyRequest = true
            return
        }
        queue.add(p)
    }

    /** Sends queued packets; runs on its own thread. */
    private fun sender() {
        try {
            while (alive) {
                val p = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                send(p.data)
            }
        } catch (_: Exception) {
            alive = false
        }
    }

    private fun packet(w: Int, h: Int, flags: Int, src: ByteBuffer, off: Int, len: Int): ByteArray {
        val out = ByteArray(6 + len)
        val hb = ByteBuffer.wrap(out, 0, 6).order(ByteOrder.LITTLE_ENDIAN)
        hb.put(2.toByte()).putShort(w.toShort()).putShort(h.toShort()).put(flags.toByte())
        src.position(off)
        src.get(out, 6, len)
        return out
    }

    /** Blocks until the viewer leaves or the screen capture stops. */
    fun run() {
        val st = Thread({ sender() }, "h264-send")
        st.isDaemon = true
        st.start()
        try {
            while (alive && Screen.running) {
                restart = false
                encodeOnce()
            }
        } finally {
            alive = false
        }
    }

    private fun encodeOnce() {
        val rw = Screen.realW
        val rh = Screen.realH
        if (rw <= 0 || rh <= 0) {
            Thread.sleep(200)
            return
        }
        var w = minOf(maxW, rw)
        w -= w % 16
        var h = (rh.toLong() * w / rw).toInt()
        h -= h % 16
        if (w < 160 || h < 160) {
            Thread.sleep(200)
            return
        }
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var surface: android.view.Surface? = null
        var vd: android.hardware.display.VirtualDisplay? = null
        val feederAlive = java.util.concurrent.atomic.AtomicBoolean(true)
        var feederThread: Thread? = null
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = enc.createInputSurface()
            enc.start()
            vd = Screen.createDisplay(w, h, surface)
            if (vd == null) {
                val encSurface = surface
                feederThread = Thread({
                    var lastSeq = -1
                    val dst = android.graphics.Rect(0, 0, w, h)
                    while (alive && feederAlive.get() && Screen.running && !restart) {
                        val f = Screen.next(lastSeq, 250) ?: Screen.current() ?: continue
                        lastSeq = f.seq
                        try {
                            val c = encSurface.lockCanvas(null)
                            if (c != null) {
                                try {
                                    c.drawBitmap(f.bmp, null, dst, null)
                                } finally {
                                    encSurface.unlockCanvasAndPost(c)
                                }
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                }, "h264-bmp-feed").apply {
                    isDaemon = true
                    start()
                }
            }
            val info = MediaCodec.BufferInfo()
            var lastCheck = System.currentTimeMillis()
            while (alive && Screen.running && !restart) {
                if (keyRequest) {
                    keyRequest = false
                    val b = Bundle()
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    try {
                        enc.setParameters(b)
                    } catch (_: Exception) {
                    }
                }
                val idx = enc.dequeueOutputBuffer(info, 50_000)
                if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val flags = (if (config) 1 else 0) or (if (key) 2 else 0)
                        enqueue(Pkt(packet(w, h, flags, buf, info.offset, info.size), config, key))
                    }
                    enc.releaseOutputBuffer(idx, false)
                }
                val now = System.currentTimeMillis()
                if (now - lastCheck > 700) {
                    lastCheck = now
                    if (Screen.realW != rw || Screen.realH != rh) restart = true   // rotated
                }
            }
        } catch (e: Exception) {
            if (alive) Thread.sleep(300)
        } finally {
            feederAlive.set(false)
            try {
                feederThread?.interrupt()
            } catch (_: Exception) {
            }
            try {
                vd?.release()
            } catch (_: Exception) {
            }
            try {
                enc.stop()
            } catch (_: Exception) {
            }
            try {
                enc.release()
            } catch (_: Exception) {
            }
            try {
                surface?.release()
            } catch (_: Exception) {
            }
        }
    }
}
