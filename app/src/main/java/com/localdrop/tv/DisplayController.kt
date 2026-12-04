package com.localdrop.tv

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Module 1: DisplayManager + Auto Mode switcher.
 * Watches physical/DeX displays with DisplayManager.DisplayListener, resolves the active
 * display (Display 1+ for DeX vs Display 0 for Phone, honoring Auto / Force Phone / Force DeX),
 * fetches live dimensions on every switch, maps controller coordinates, and notifies listeners
 * (WebSocket broadcaster, Screen capture, QR presenter, Overlay manager).
 */
object DisplayController {
    data class State(
        val mode: String,
        val displayId: Int,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val layerStack: Int,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", "display")
            .put("mode", mode)
            .put("display", displayId)
            .put("width", width)
            .put("height", height)
            .put("dpi", dpi)
            .put("control_mode", Cfg.controlMode)
    }

    @Volatile var state: State = State("phone", Display.DEFAULT_DISPLAY, 1080, 1920, 320, 0)
        private set

    @Volatile var seq: Int = 1
        private set

    private var appCtx: Context? = null
    private var dm: DisplayManager? = null
    private var registered = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(State, Boolean) -> Unit>()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            BlackBox.record("STATE", "DISPLAY", "DisplayManager onDisplayAdded", "id" to displayId)
            refresh(forceNotify = true)
        }

        override fun onDisplayRemoved(displayId: Int) {
            BlackBox.record("STATE", "DISPLAY", "DisplayManager onDisplayRemoved", "id" to displayId)
            refresh(forceNotify = true)
        }

        override fun onDisplayChanged(displayId: Int) {
            refresh(forceNotify = displayId == state.displayId)
        }
    }

    @Synchronized
    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (dm == null) dm = c.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        if (!registered) {
            try {
                dm?.registerDisplayListener(displayListener, mainHandler)
                registered = true
            } catch (e: Exception) {
                Cfg.lastError = "DisplayListener init failed: ${e.message}"
            }
        }
        refresh(forceNotify = false)
    }

    @Synchronized
    fun release() {
        if (registered) {
            try {
                dm?.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            registered = false
        }
    }

    fun addListener(cb: (State, Boolean) -> Unit) {
        listeners.addIfAbsent(cb)
    }

    fun removeListener(cb: (State, Boolean) -> Unit) {
        listeners.remove(cb)
    }

    /**
     * Re-evaluates all valid displays and updates ActiveDisplay + dimensions immediately.
     * Mode = "dex" when Display 1 (or any valid non-default external display) is selected, else "phone".
     */
    @Synchronized
    fun refresh(forceNotify: Boolean = true): State {
        val c = appCtx ?: return state
        val prev = state
        val all = Util.displays(c)
        val ext = all.firstOrNull { it.id == 1 && it.valid } ?: all.firstOrNull { !it.isDefault && it.valid }
        val phone = all.firstOrNull { it.isDefault } ?: Util.DisplayInfo(Display.DEFAULT_DISPLAY, "Phone", 1080, 1920, 320, true, 0, true)

        val chosen = when (Cfg.controlMode) {
            Cfg.MODE_PHONE -> phone
            Cfg.MODE_DEX -> {
                if (ext == null) {
                    Cfg.lastError = "Force DeX enabled, but no valid external display connected"
                }
                ext ?: phone
            }
            else -> ext ?: phone
        }

        val sz = Util.displaySize(c, chosen.id)
        val newMode = if (!chosen.isDefault && chosen.id != Display.DEFAULT_DISPLAY) "dex" else "phone"
        val next = State(
            mode = newMode,
            displayId = chosen.id,
            width = sz[0].coerceAtLeast(1),
            height = sz[1].coerceAtLeast(1),
            dpi = sz[2].coerceAtLeast(1),
            layerStack = chosen.layerStack,
        )

        val changed = (next != prev)
        state = next
        if (changed) {
            seq++
            BlackBox.bump("display.switch")
            BlackBox.record(
                "STATE",
                "DISPLAY",
                "ActiveDisplay switched",
                "from" to "${prev.mode}:D${prev.displayId}(${prev.width}x${prev.height})",
                "to" to "${next.mode}:D${next.displayId}(${next.width}x${next.height}@${next.dpi})",
                "controlMode" to Cfg.controlMode,
                "ls" to next.layerStack,
            )
        }
        if (changed || forceNotify) {
            for (cb in listeners) {
                try {
                    cb(next, changed)
                } catch (_: Exception) {
                }
            }
        }
        return next
    }

    /**
     * Maps controller viewport coordinates to target ActiveDisplay pixel coordinates:
     * X_target = (X_controller / controller_width) * active_display_width
     * Y_target = (Y_controller / controller_height) * active_display_height
     */
    fun mapCoordinates(xCtrl: Double, yCtrl: Double, ctrlW: Double, ctrlH: Double): FloatArray {
        val s = state
        val cw = if (ctrlW > 1.0) ctrlW else 1.0
        val ch = if (ctrlH > 1.0) ctrlH else 1.0
        val tx = ((xCtrl / cw) * s.width).toFloat().coerceIn(0f, (s.width - 1).coerceAtLeast(0).toFloat())
        val ty = ((yCtrl / ch) * s.height).toFloat().coerceIn(0f, (s.height - 1).coerceAtLeast(0).toFloat())
        return floatArrayOf(tx, ty)
    }
}
