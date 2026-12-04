package com.localdrop.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Full-screen remote control of another LocalDrop device:
 * live picture (hardware H.264, or JPEG for older servers), direct touch or mouse mode,
 * Android / Samsung DeX shortcuts, keyboard, file and clipboard sending.
 */
class ControlActivity : Activity() {
    companion object {
        const val EXTRA_IP = "ip"
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"
        private const val REQ_FILES = 21

        // quality presets: width, H.264 bitrate, JPEG quality, fps
        val PRESETS = arrayOf(intArrayOf(960, 3_000_000, 45, 30), intArrayOf(1280, 6_000_000, 60, 60), intArrayOf(1920, 10_000_000, 75, 60))
    }

    private lateinit var host: Host
    private val vp = Viewport()
    private val bg = Executors.newSingleThreadExecutor()
    @Volatile private var alive = true

    private lateinit var root: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var frameView: FrameView
    private lateinit var cursor: CursorOverlay
    private lateinit var touchLayer: View
    private lateinit var status: TextView
    private lateinit var warn: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var mouseBar: LinearLayout
    private lateinit var kbRow: LinearLayout
    private lateinit var kbEdit: EditText
    private lateinit var modeBtn: Button
    private lateinit var dragBtn: Button
    private lateinit var dexPadBtn: Button
    private lateinit var showBars: Button
    private lateinit var volHud: TextView
    private lateinit var dpadOverlay: LinearLayout

    private var videoWs: WsClient? = null
    private var inputWs: WsClient? = null
    private var decoder: H264Decoder? = null
    private var surface: Surface? = null
    private var useH264 = false
    private var direct = true
    private var dragLatched = false
    private var dexPadOn = false
    private var rtt = -1L
    private var jpegFrames = 0
    private var lastFrames = 0
    private var fps = 0
    private var hostW = 0
    private var hostH = 0
    private var lastLaunchName = ""
    private val hideHud = Runnable { if (::volHud.isInitialized) volHud.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        Db.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ip = intent.getStringExtra(EXTRA_IP) ?: run { finish(); return }
        val port = intent.getIntExtra(EXTRA_PORT, Cfg.PORT)
        host = Host(ip, port, intent.getStringExtra(EXTRA_NAME) ?: ip, "android", true, true, false, "", false, 0, 0)
        direct = Cfg.directTouch
        buildUi()
        immersive()
        status.text = getString(R.string.ctl_connecting)
        bg.execute { prepare() }
        Ui.main.postDelayed(ticker, 1000)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onDestroy() {
        alive = false
        Ui.main.removeCallbacks(ticker)
        videoWs?.close()
        inputWs?.close()
        decoder?.release()
        surface?.release()
        bg.shutdownNow()
        super.onDestroy()
    }

    // ================================================================== UI
    private fun bar(): LinearLayout {
        val b = Ui.hbox(this)
        b.setBackgroundColor(Color.argb(200, 7, 17, 26))
        val p = Ui.dp(this, 4)
        b.setPadding(p, p, p, p)
        return b
    }

    private fun tool(row: LinearLayout, label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 15f
        b.setTextColor(Color.WHITE)
        b.background = Ui.round(Ui.CARD2, Ui.dp(this, 9).toFloat())
        b.minWidth = Ui.dp(this, 44)
        b.minimumWidth = Ui.dp(this, 44)
        b.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0)
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 42))
        lp.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0)
        row.addView(b, lp)
        return b
    }

    private fun scrollRow(inner: LinearLayout): HorizontalScrollView {
        val s = HorizontalScrollView(this)
        s.isHorizontalScrollBarEnabled = false
        s.addView(inner)
        return s
    }

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        texture = TextureView(this)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                applyTransform()
                if (useH264 && videoWs == null) bg.execute { connectVideo() }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = applyTransform()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                decoder?.release()
                decoder = null
                surface?.release()
                surface = null
                videoWs?.close()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        root.addView(texture, match)

        frameView = FrameView(this, vp)
        frameView.visibility = View.GONE
        root.addView(frameView, match)

        cursor = CursorOverlay(this, vp)
        root.addView(cursor, match)

        touchLayer = View(this)
        touchLayer.setOnTouchListener { _, ev -> onTouch(ev); true }
        root.addView(touchLayer, match)

        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            vp.vw = (r - l).coerceAtLeast(1)
            vp.vh = (b - t).coerceAtLeast(1)
            applyTransform()
        }

        // ---------- top bar
        topBar = bar()
        tool(topBar, "\u2715") { finish() }
        status = Ui.text(this, "", 13f, Ui.TEXT)
        status.setSingleLine()
        topBar.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeBtn = tool(topBar, "") { setMode(!direct) }
        tool(topBar, "📺") {
            dpadOverlay.visibility = if (dpadOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        tool(topBar, "🔄") { send(JSONObject().put("action", "switch_display")) }
        tool(topBar, getString(R.string.ctl_fit)) { vp.reset(); applyTransform() }
        tool(topBar, getString(R.string.ctl_quality)) { pickQuality() }
        tool(topBar, "\u25BE") { setBars(false) }
        val topLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        root.addView(topBar, topLp)

        warn = Ui.text(this, getString(R.string.ctl_no_input), 13f, Color.WHITE)
        warn.setBackgroundColor(Ui.RED)
        warn.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6))
        warn.visibility = View.GONE
        val warnLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        warnLp.topMargin = Ui.dp(this, 52)
        root.addView(warn, warnLp)

        // ---------- bottom: keyboard row + navigation / shortcuts
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.VERTICAL

        kbRow = bar()
        kbEdit = EditText(this)
        kbEdit.hint = getString(R.string.ctl_type_here)
        kbEdit.setTextColor(Color.WHITE)
        kbEdit.setHintTextColor(Ui.MUTED)
        kbEdit.setSingleLine()
        kbEdit.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        kbEdit.addTextChangedListener(typer)
        kbEdit.setOnEditorActionListener { _, _, _ -> sendKey("enter"); clearTyped(); true }
        kbEdit.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DEL && kbEdit.text.isEmpty()) {
                sendKey("backspace")
                true
            } else false
        }
        kbRow.addView(kbEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tool(kbRow, "\u232B") { sendKey("backspace") }
        tool(kbRow, "\u21B5") { sendKey("enter"); clearTyped() }
        tool(kbRow, "\u2715") { showKeyboard(false) }
        kbRow.visibility = View.GONE
        bottom.addView(kbRow)

        mouseBar = bar()
        val mRow = Ui.hbox(this)
        tool(mRow, getString(R.string.ctl_mouse_left)) { send(JSONObject().put("action", "click").put("button", "left")) }
        dragBtn = tool(mRow, getString(R.string.ctl_mouse_drag)) { toggleDragLatch() }
        tool(mRow, getString(R.string.ctl_mouse_right)) { send(JSONObject().put("action", "click").put("button", "right")) }
        tool(mRow, "⬆") { send(JSONObject().put("action", "scroll").put("dy", 360.0).put("dx", 0.0)) }
        tool(mRow, "⬇") { send(JSONObject().put("action", "scroll").put("dy", -360.0).put("dx", 0.0)) }
        dexPadBtn = tool(mRow, getString(R.string.ctl_mouse_dexpad)) { toggleDexPad() }
        mouseBar.addView(scrollRow(mRow), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bottom.addView(mouseBar)

        bottomBar = bar()
        val row = Ui.hbox(this)
        tool(row, "\u25C1") { global("back") }
        tool(row, "\u25CB") { global("home") }
        tool(row, "\u25A2") { global("recents") }
        tool(row, "\uD83D\uDD14") { global("notifications") }
        tool(row, getString(R.string.ctl_volume)) { volumeDialog() }
        tool(row, getString(R.string.ctl_apps)) { appsDialog() }
        tool(row, "\u2328") { showKeyboard(true) }
        tool(row, "\uD83D\uDCE4") { pickFiles() }
        tool(row, getString(R.string.ctl_shortcuts)) { shortcuts() }
        tool(row, "\u2212") { vp.zoomBy(1 / 1.4f, vp.vw / 2f, vp.vh / 2f); applyTransform() }
        tool(row, "+") { vp.zoomBy(1.4f, vp.vw / 2f, vp.vh / 2f); applyTransform() }
        bottomBar.addView(scrollRow(row), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bottom.addView(bottomBar)
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        volHud = Ui.text(this, "", 15f, Color.WHITE, true)
        volHud.background = Ui.round(Color.argb(210, 15, 29, 43), Ui.dp(this, 18).toFloat(), 1, Ui.ACCENT)
        volHud.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8))
        volHud.visibility = View.GONE
        root.addView(volHud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        showBars = Button(this)
        showBars.text = "\u25B4"
        showBars.setTextColor(Color.WHITE)
        showBars.background = Ui.round(Color.argb(150, 14, 165, 233), Ui.dp(this, 20).toFloat())
        showBars.setOnClickListener { setBars(true) }
        showBars.visibility = View.GONE
        val sbLp = FrameLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44), Gravity.TOP or Gravity.END)
        sbLp.setMargins(0, Ui.dp(this, 8), Ui.dp(this, 8), 0)
        root.addView(showBars, sbLp)

        dpadOverlay = buildDpadOverlay()
        dpadOverlay.visibility = View.GONE
        val dpLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        dpLp.bottomMargin = Ui.dp(this, 68)
        root.addView(dpadOverlay, dpLp)

        setContentView(root)
        setMode(direct)
    }

    private fun sendDpad(k: String) = send(JSONObject().put("action", "dpad").put("key", k))

    private fun dpadBtn(txt: String, bgCol: Int = Color.argb(230, 30, 41, 59), wDp: Int = 58, hDp: Int = 48, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = txt
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = Ui.round(bgCol, Ui.dp(this@ControlActivity, 12).toFloat(), 1, Ui.BORDER)
            setPadding(Ui.dp(this@ControlActivity, 6), 0, Ui.dp(this@ControlActivity, 6), 0)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(Ui.dp(this@ControlActivity, wDp), Ui.dp(this@ControlActivity, hDp)).apply {
                setMargins(Ui.dp(this@ControlActivity, 4), Ui.dp(this@ControlActivity, 4), Ui.dp(this@ControlActivity, 4), Ui.dp(this@ControlActivity, 4))
            }
        }
    }

    private fun buildDpadOverlay(): LinearLayout {
        val wrap = Ui.vbox(this)
        wrap.gravity = Gravity.CENTER_HORIZONTAL
        wrap.background = Ui.round(Color.argb(225, 11, 18, 32), Ui.dp(this, 18).toFloat(), 1, Ui.ACCENT)
        val p = Ui.dp(this, 10)
        wrap.setPadding(p, p, p, p)

        val head = Ui.hbox(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(this, "📺 TV Remote / D-Pad", 13.5f, Ui.ACCENT, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(dpadBtn("✕", Color.argb(210, 51, 65, 85), 36, 32) { dpadOverlay.visibility = View.GONE })
        wrap.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val rTop = Ui.hbox(this).apply { gravity = Gravity.CENTER }
        rTop.addView(dpadBtn("◀", wDp = 52, hDp = 42) { sendDpad("back") })
        rTop.addView(dpadBtn("▲", Color.argb(240, 14, 165, 233), 64, 52) { sendDpad("up") })
        rTop.addView(dpadBtn("⌂", wDp = 52, hDp = 42) { sendDpad("home") })
        wrap.addView(rTop)

        val rMid = Ui.hbox(this).apply { gravity = Gravity.CENTER }
        rMid.addView(dpadBtn("◀", Color.argb(240, 14, 165, 233), 58, 56) { sendDpad("left") })
        rMid.addView(dpadBtn("OK", Ui.ACCENT, 64, 56) { sendDpad("ok") })
        rMid.addView(dpadBtn("▶", Color.argb(240, 14, 165, 233), 58, 56) { sendDpad("right") })
        wrap.addView(rMid)

        val rBot = Ui.hbox(this).apply { gravity = Gravity.CENTER }
        rBot.addView(dpadBtn("☰", wDp = 52, hDp = 42) { sendDpad("menu") })
        rBot.addView(dpadBtn("▼", Color.argb(240, 14, 165, 233), 64, 52) { sendDpad("down") })
        rBot.addView(dpadBtn("▢", wDp = 52, hDp = 42) { sendDpad("recents") })
        wrap.addView(rBot)

        val rMed = Ui.hbox(this).apply { gravity = Gravity.CENTER }
        rMed.addView(dpadBtn("🔉", wDp = 46, hDp = 38) { sendDpad("vol_down") })
        rMed.addView(dpadBtn("🔇", wDp = 46, hDp = 38) { sendDpad("mute") })
        rMed.addView(dpadBtn("🔊", wDp = 46, hDp = 38) { sendDpad("vol_up") })
        rMed.addView(dpadBtn("⏯", wDp = 46, hDp = 38) { sendDpad("playpause") })
        wrap.addView(rMed)
        return wrap
    }

    private fun setBars(show: Boolean) {
        topBar.visibility = if (show) View.VISIBLE else View.GONE
        bottomBar.visibility = if (show) View.VISIBLE else View.GONE
        mouseBar.visibility = if (show && !direct) View.VISIBLE else View.GONE
        if (!show) kbRow.visibility = View.GONE
        showBars.visibility = if (show) View.GONE else View.VISIBLE
    }

    private fun setMode(d: Boolean) {
        if (d && dragLatched) toggleDragLatch()
        direct = d
        Cfg.directTouch = d
        modeBtn.text = getString(if (d) R.string.ctl_mode_touch else R.string.ctl_mode_mouse)
        cursor.show = !d
        cursor.invalidate()
        if (::mouseBar.isInitialized) mouseBar.visibility = if (!d && bottomBar.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        if (::dexPadBtn.isInitialized) dexPadBtn.visibility = if (host.platform == "android") View.VISIBLE else View.GONE
        videoWs?.send(if (d) "c0" else "c1")
    }

    private fun toggleDragLatch() {
        dragLatched = !dragLatched
        dragBtn.text = getString(if (dragLatched) R.string.ctl_mouse_drag_on else R.string.ctl_mouse_drag)
        dragBtn.background = Ui.round(if (dragLatched) Ui.ACCENT else Ui.CARD2, Ui.dp(this, 9).toFloat())
        send(JSONObject().put("action", if (dragLatched) "down" else "up").put("button", "left"))
    }

    private fun toggleDexPad() {
        dexPadOn = !dexPadOn
        dexPadBtn.background = Ui.round(if (dexPadOn) Ui.ACCENT else Ui.CARD2, Ui.dp(this, 9).toFloat())
        send(JSONObject().put("action", "dex_pad").put("on", dexPadOn))
        showVolHud(if (dexPadOn) "ماوس DeX مفعّل (افتح لوحة اللمس على الهاتف)" else "ماوس عادي")
    }

    private fun showVolHud(txt: String) {
        Ui.main.post {
            if (!::volHud.isInitialized) return@post
            volHud.text = txt
            volHud.visibility = View.VISIBLE
            Ui.main.removeCallbacks(hideHud)
            Ui.main.postDelayed(hideHud, 1000)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (Cfg.remoteVolumeKeys && host.platform == "android") {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    send(JSONObject().put("action", "volume").put("dir", "up"))
                    showVolHud(getString(R.string.ctl_vol_up))
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    send(JSONObject().put("action", "volume").put("dir", "down"))
                    showVolHud(getString(R.string.ctl_vol_down))
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun applyTransform() {
        if (!::texture.isInitialized) return
        val r = vp.rect()
        val m = Matrix()
        m.setScale(r.width() / vp.vw, r.height() / vp.vh)
        m.postTranslate(r.left, r.top)
        texture.setTransform(m)
        texture.invalidate()
        frameView.invalidate()
        cursor.invalidate()
    }

    private val ticker: Runnable = object : Runnable {
        override fun run() {
            if (!alive) return
            val total = (decoder?.frames ?: 0) + jpegFrames
            fps = total - lastFrames
            lastFrames = total
            inputWs?.send("p " + SystemClock.elapsedRealtime())
            val codec = if (useH264) "H.264" else "JPEG"
            val ping = if (rtt >= 0) "${rtt}ms" else "--"
            val state = if (videoWs?.open == true) "" else "  \u00B7  " + getString(R.string.ctl_reconnecting)
            status.text = "${host.name}  \u00B7  \uD83D\uDCF6 $ping  \u00B7  $fps fps  \u00B7  $codec$state"
            Ui.main.postDelayed(this, 1000)
        }
    }

    // ================================================================== connection
    private fun prepare() {
        val p = Net.ping(host.ip, host.port, 3000)
        if (p == null) {
            Ui.main.post { status.text = getString(R.string.ctl_unreachable) }
            Ui.main.postDelayed({ if (alive) bg.execute { prepare() } }, 2500)
            return
        }
        host = p
        hostW = p.sw
        hostH = p.sh
        Ui.main.post {
            warn.visibility = if (p.platform == "android" && !p.input) View.VISIBLE else View.GONE
            if (::dexPadBtn.isInitialized) dexPadBtn.visibility = if (p.platform == "android") View.VISIBLE else View.GONE
        }
        if (!Net.checkAccess(host)) {
            Ui.main.post { askPassword() }
            return
        }
        Net.remember(host)
        useH264 = host.h264
        Ui.main.post {
            texture.visibility = if (useH264) View.VISIBLE else View.GONE
            frameView.visibility = if (useH264) View.GONE else View.VISIBLE
        }
        connectInput()
        if (!useH264 || surface != null) connectVideo()
        Ui.main.postDelayed(pinger, 3000)
    }

    /** Re-checks the host every few seconds (e.g. the accessibility service got enabled). */
    private val pinger: Runnable = object : Runnable {
        override fun run() {
            if (!alive) return
            bg.execute {
                Net.ping(host.ip, host.port, 2000)?.let { p ->
                    hostW = p.sw
                    hostH = p.sh
                    Ui.main.post { warn.visibility = if (p.platform == "android" && !p.input) View.VISIBLE else View.GONE }
                }
            }
            Ui.main.postDelayed(this, 4000)
        }
    }

    private fun askPassword() {
        Ui.prompt(this, getString(R.string.ctl_password_title, host.name), getString(R.string.password_hint), true) { pw ->
            bg.execute {
                if (Net.login(host, pw)) prepare()
                else Ui.main.post {
                    Ui.toast(this, getString(R.string.wrong_password))
                    askPassword()
                }
            }
        }
    }

    private fun q(): String {
        val a = "cid=" + Cfg.cid
        val t = Cfg.token(host.key)
        return if (t.isEmpty()) a else a + "&auth=" + t
    }

    private fun connectInput() {
        inputWs?.close()
        val ws = WsClient(host, "/api/remote/ws?" + q(),
            onText = { t ->
                when {
                    t.startsWith("P") -> t.substring(1).trim().toLongOrNull()?.let { rtt = SystemClock.elapsedRealtime() - it }
                    t == "L1" -> Ui.toast(this, getString(R.string.ctl_apps_launched, lastLaunchName.ifEmpty { "OK" }))
                    t.startsWith("L0") -> Ui.toast(this, getString(R.string.ctl_apps_failed, t.drop(2).trim()))
                }
            },
            onBinary = {},
            onClose = { if (alive) Ui.main.postDelayed({ if (alive) bg.execute { connectInput() } }, 1000) })
        inputWs = ws
        ws.connect()
    }

    private fun connectVideo() {
        if (!alive) return
        videoWs?.close()
        val pr = PRESETS[Cfg.quality]
        val path = if (useH264) "/api/remote/h264-ws?w=${pr[0]}&b=${pr[1]}&fps=${pr[3]}&cur=client&" + q()
        else "/api/remote/screen-ws?w=${pr[0]}&q=${pr[2]}&fps=${minOf(pr[3], 30)}&cur=client&" + q()
        if (useH264) {
            val s = surface ?: return
            decoder?.release()
            decoder = H264Decoder(s, { videoWs?.send("k") }) { w, h ->
                vp.cw = w
                vp.ch = h
                Ui.main.post { applyTransform() }
            }
        }
        val dec = decoder
        lateinit var ws: WsClient
        ws = WsClient(host, path,
            onText = { t ->
                when {
                    t.startsWith("C ") -> {
                        val a = t.split(" ")
                        if (a.size >= 3) {
                            cursor.cx = (a[1].toFloatOrNull() ?: 5000f) / 10000f
                            cursor.cy = (a[2].toFloatOrNull() ?: 5000f) / 10000f
                            cursor.postInvalidate()
                        }
                    }
                    t == "NOSCREEN" -> Ui.main.post { status.text = getString(R.string.ctl_no_screen) }
                    t == "DENIED" -> Ui.main.post { Ui.toast(this, getString(R.string.ctl_denied)); finish() }
                }
            },
            onBinary = { b ->
                if (useH264) {
                    dec?.onPacket(b)
                } else if (frameView.apply(b)) {
                    jpegFrames++
                    ws.send("a")
                }
            },
            onClose = {
                if (alive) Ui.main.postDelayed({ if (alive) bg.execute { connectVideo() } }, 1000)
            })
        videoWs = ws
        ws.connect()
        Ui.main.postDelayed({ ws.send(if (direct) "c0" else "c1") }, 600)
    }

    private fun pickQuality() {
        val names = arrayOf(getString(R.string.q_fast), getString(R.string.q_balanced), getString(R.string.q_sharp))
        AlertDialog.Builder(this)
            .setTitle(R.string.ctl_quality)
            .setSingleChoiceItems(names, Cfg.quality) { d, which ->
                Cfg.quality = which
                d.dismiss()
                bg.execute { connectVideo() }
            }
            .show()
    }

    // ================================================================== input out
    private val sendPool = Executors.newSingleThreadExecutor()

    private fun send(j: JSONObject) {
        val ws = inputWs
        if (ws != null && ws.send(j.toString())) return
        sendPool.execute {
            try {
                Net.request(host, "/api/remote/input", "POST", j, 2500)
            } catch (_: Exception) {
            }
        }
    }

    private fun global(what: String) {
        if (host.platform == "android") {
            send(JSONObject().put("action", "global").put("what", what))
            return
        }
        // Windows PC: the same buttons as keyboard shortcuts
        when (what) {
            "back" -> sendKey("escape")
            "home" -> sendKey("d", "win")
            "recents" -> sendKey("tab", "win")
            "notifications" -> sendKey("a", "win")
            "lock" -> sendKey("l", "win")
            "screenshot" -> sendKey("printscreen")
        }
    }

    private fun sendKey(k: String, vararg mods: String) {
        val m = JSONArray()
        for (x in mods) m.put(x)
        send(JSONObject().put("action", "key").put("key", k).put("mods", m))
    }

    // keyboard: everything typed in the box goes to the remote field live
    private var typed = ""
    private var ignoreTyping = false
    private val typer = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(e: Editable?) {
            if (ignoreTyping) return
            val now = e?.toString() ?: ""
            val old = typed
            typed = now
            when {
                now.startsWith(old) -> {
                    val add = now.substring(old.length)
                    if (add.isNotEmpty()) send(JSONObject().put("action", "text").put("text", add))
                }
                old.startsWith(now) -> {
                    val n = old.codePointCount(now.length, old.length)
                    if (n > 0) send(JSONObject().put("action", "key").put("key", "backspace").put("count", n))
                }
                else -> {
                    var p = 0
                    while (p < old.length && p < now.length && old[p] == now[p]) p++
                    val del = old.codePointCount(p, old.length)
                    if (del > 0) send(JSONObject().put("action", "key").put("key", "backspace").put("count", del))
                    val add = now.substring(p)
                    if (add.isNotEmpty()) send(JSONObject().put("action", "text").put("text", add))
                }
            }
        }
    }

    private fun clearTyped() {
        ignoreTyping = true
        kbEdit.setText("")
        typed = ""
        ignoreTyping = false
    }

    private fun showKeyboard(show: Boolean) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) {
            setBars(true)
            kbRow.visibility = View.VISIBLE
            kbEdit.requestFocus()
            imm.showSoftInput(kbEdit, InputMethodManager.SHOW_IMPLICIT)
        } else {
            imm.hideSoftInputFromWindow(kbEdit.windowToken, 0)
            kbRow.visibility = View.GONE
            clearTyped()
        }
    }

    private fun volumeDialog() {
        val box = Ui.vbox(this, 14)
        box.setBackgroundColor(Ui.BG)
        box.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val r1 = Ui.hbox(this)
        r1.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_vol_down), Ui.CARD2) {
            send(JSONObject().put("action", "volume").put("dir", "down"))
        }))
        r1.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_vol_mute), Ui.CARD2) {
            send(JSONObject().put("action", "volume").put("dir", "mute"))
        }))
        r1.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_vol_up), Ui.ACCENT) {
            send(JSONObject().put("action", "volume").put("dir", "up"))
        }))
        box.addView(r1)

        val r2 = Ui.hbox(this)
        r2.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_media_prev), Ui.CARD2) {
            send(JSONObject().put("action", "media").put("cmd", "prev"))
        }))
        r2.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_media_play), Ui.CARD2) {
            send(JSONObject().put("action", "media").put("cmd", "playpause"))
        }))
        r2.addView(Ui.weight(Ui.button(this, getString(R.string.ctl_media_next), Ui.CARD2) {
            send(JSONObject().put("action", "media").put("cmd", "next"))
        }))
        box.addView(r2)

        box.addView(Ui.divider(this))
        box.addView(Ui.switchRow(this, getString(R.string.set_vol_keys), getString(R.string.set_vol_keys_sub), Cfg.remoteVolumeKeys) {
            Cfg.remoteVolumeKeys = it
        })

        AlertDialog.Builder(this)
            .setTitle(R.string.ctl_vol_title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun loadCustomApps(): MutableList<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val a = JSONArray(Cfg.customApps)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val n = o.optString("name", "").trim()
                val t = o.optString("target", "").trim()
                if (n.isNotEmpty() && t.isNotEmpty()) out.add(n to t)
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveCustomApps(list: List<Pair<String, String>>) {
        val a = JSONArray()
        for ((n, t) in list) a.put(JSONObject().put("name", n).put("target", t))
        Cfg.customApps = a.toString()
    }

    private fun launchAppTarget(name: String, target: String) {
        lastLaunchName = name
        send(JSONObject().put("action", "launch").put("target", target))
    }

    private fun appsDialog() {
        val box = Ui.vbox(this, 12)
        box.setBackgroundColor(Ui.BG)
        box.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val search = Ui.inputField(this, getString(R.string.ctl_apps_search), "", false, true)
        box.addView(search)
        val addBtn = Ui.button(this, getString(R.string.ctl_apps_add), Ui.ACCENT) {}
        box.addView(Ui.full(addBtn, 2))
        val sv = ScrollView(this)
        val listCol = Ui.vbox(this)
        listCol.addView(Ui.text(this, getString(R.string.ctl_apps_loading), 13f, Ui.MUTED))
        sv.addView(listCol)
        box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 340)))

        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.ctl_apps_title, host.name))
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        var remoteApps = emptyList<Pair<String, String>>()

        fun renderList(q: String) {
            listCol.removeAllViews()
            val query = q.trim().lowercase()
            val custom = loadCustomApps()
            for ((idx, pair) in custom.withIndex()) {
                if (query.isNotEmpty() && !pair.first.lowercase().contains(query) && !pair.second.lowercase().contains(query)) continue
                val row = Ui.hbox(this)
                row.background = Ui.round(Ui.CARD, Ui.dp(this, 10).toFloat(), 1, Ui.ACCENT)
                row.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
                row.layoutParams = lp
                val lbl = Ui.vbox(this)
                lbl.addView(Ui.text(this, "\u2B50 ${pair.first}", 14f, Ui.TEXT, true))
                lbl.addView(Ui.text(this, pair.second, 11f, Ui.MUTED))
                row.addView(lbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(Ui.button(this, "\u2715", Ui.CARD2) {
                    val m = loadCustomApps()
                    if (idx < m.size) m.removeAt(idx)
                    saveCustomApps(m)
                    renderList(search.text.toString())
                })
                row.setOnClickListener {
                    launchAppTarget(pair.first, pair.second)
                    dlg.dismiss()
                }
                listCol.addView(row)
            }
            for (pair in remoteApps) {
                if (query.isNotEmpty() && !pair.first.lowercase().contains(query) && !pair.second.lowercase().contains(query)) continue
                val row = Ui.hbox(this)
                row.background = Ui.round(Ui.CARD, Ui.dp(this, 10).toFloat(), 1, Ui.BORDER)
                row.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
                row.layoutParams = lp
                val lbl = Ui.vbox(this)
                lbl.addView(Ui.text(this, pair.first, 14f, Ui.TEXT, true))
                lbl.addView(Ui.text(this, pair.second, 11f, Ui.MUTED))
                row.addView(lbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnClickListener {
                    launchAppTarget(pair.first, pair.second)
                    dlg.dismiss()
                }
                listCol.addView(row)
            }
        }

        addBtn.setOnClickListener {
            val form = Ui.vbox(this, 14)
            form.setBackgroundColor(Ui.BG)
            val eName = Ui.inputField(this, getString(R.string.ctl_apps_name_hint), "", false, true)
            val eTarget = Ui.inputField(this, getString(R.string.ctl_apps_target_hint), "", false, true)
            form.addView(eName)
            form.addView(eTarget)
            AlertDialog.Builder(this)
                .setTitle(R.string.ctl_apps_add)
                .setView(form)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val n = eName.text.toString().trim()
                    val t = eTarget.text.toString().trim()
                    if (n.isNotEmpty() && t.isNotEmpty()) {
                        val m = loadCustomApps()
                        m.add(0, n to t)
                        saveCustomApps(m)
                        renderList(search.text.toString())
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) = renderList(e?.toString() ?: "")
        })

        renderList("")
        bg.execute {
            val list = ArrayList<Pair<String, String>>()
            try {
                val r = Net.request(host, "/api/apps", "GET", null, 4000)
                if (r.ok) {
                    val arr = r.json.optJSONArray("apps")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val n = o.optString("name", "")
                            val pkg = o.optString("pkg", "")
                            if (n.isNotEmpty() && pkg.isNotEmpty()) list.add(n to pkg)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            Ui.main.post {
                remoteApps = list
                renderList(search.text.toString())
            }
        }
        dlg.show()
    }

    private fun shortcuts() {
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (host.platform == "android") {
            items.add(getString(R.string.sc_back) to { global("back") })
            items.add(getString(R.string.sc_home) to { global("home") })
            items.add(getString(R.string.sc_recents) to { global("recents") })
            items.add(getString(R.string.sc_notif) to { global("notifications") })
            items.add(getString(R.string.sc_quick) to { global("quick") })
            items.add(getString(R.string.sc_screenshot) to { global("screenshot") })
            items.add(getString(R.string.sc_split) to { global("split") })
            items.add(getString(R.string.sc_power) to { global("power") })
            items.add(getString(R.string.sc_lock) to { global("lock") })
            items.add(getString(R.string.ctl_vol_up) to { send(JSONObject().put("action", "volume").put("dir", "up")) })
            items.add(getString(R.string.ctl_vol_down) to { send(JSONObject().put("action", "volume").put("dir", "down")) })
            items.add(getString(R.string.ctl_vol_mute) to { send(JSONObject().put("action", "volume").put("dir", "mute")) })
            items.add(getString(R.string.ctl_media_play) to { send(JSONObject().put("action", "media").put("cmd", "playpause")) })
            items.add(getString(R.string.ctl_apps) to { appsDialog() })
            items.add(getString(R.string.sc_vol_keys_toggle) to {
                Cfg.remoteVolumeKeys = !Cfg.remoteVolumeKeys
                Ui.toast(this, if (Cfg.remoteVolumeKeys) "✓ أزرار الصوت تتحكم بالجهاز البعيد" else "أزرار الصوت للتحكم بهذا الهاتف")
            })
        } else {
            items.add(getString(R.string.sc_alttab) to { sendKey("tab", "alt") })
            items.add(getString(R.string.sc_esc) to { sendKey("escape") })
            items.add(getString(R.string.sc_enter) to { sendKey("enter") })
            items.add(getString(R.string.sc_delete) to { sendKey("delete") })
        }
        items.add(getString(R.string.sc_copy) to { sendKey("c", "ctrl") })
        items.add(getString(R.string.sc_paste) to { sendKey("v", "ctrl") })
        items.add(getString(R.string.sc_cut) to { sendKey("x", "ctrl") })
        items.add(getString(R.string.sc_selall) to { sendKey("a", "ctrl") })
        items.add(getString(R.string.sc_rightclick) to { send(JSONObject().put("action", "click").put("button", "right")) })
        items.add(getString(R.string.sc_send_clip) to { sendClipboard(true) })
        items.add(getString(R.string.sc_send_text) to {
            Ui.multiPrompt(this, getString(R.string.sc_send_text), getString(R.string.ctl_type_here)) { t ->
                if (t.isNotBlank()) bg.execute {
                    val ok = Net.sendText(host, t)
                    if (ok) Db.addText(t, host.name, host.ip, "out")
                    Ui.toast(this, getString(if (ok) R.string.sent_ok else R.string.send_failed))
                }
            }
        })
        items.add(getString(R.string.sc_send_files) to { pickFiles() })
        AlertDialog.Builder(this)
            .setTitle(R.string.ctl_shortcuts)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun sendClipboard(paste: Boolean) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        if (t.isEmpty()) {
            Ui.toast(this, getString(R.string.clip_empty))
            return
        }
        bg.execute {
            val ok = Net.sendClipboard(host, t, paste)
            Ui.toast(this, getString(if (ok) R.string.sent_ok else R.string.send_failed))
        }
    }

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = "*/*"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            startActivityForResult(Intent.createChooser(i, getString(R.string.sc_send_files)), REQ_FILES)
        } catch (_: Exception) {
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILES && resultCode == RESULT_OK && data != null) {
            Transfer.sendFiles(this, host, MainActivity.urisFrom(data))
        }
    }

    // ================================================================== touch in
    private var lastMoveSent = 0L

    private fun onTouch(ev: MotionEvent) {
        if (direct) directTouch(ev) else mouseTouch(ev)
    }

    /** Finger = finger: every pointer is sent with its own id (multi-touch, pinch, long press). */
    private fun directTouch(ev: MotionEvent) {
        val am = ev.actionMasked
        val ai = ev.actionIndex
        if (am == MotionEvent.ACTION_MOVE) {
            val now = SystemClock.uptimeMillis()
            if (now - lastMoveSent < 14) return
            lastMoveSent = now
        }
        val pts = JSONArray()
        for (i in 0 until ev.pointerCount) {
            val n = vp.norm(ev.getX(i), ev.getY(i))
            val s = when {
                am == MotionEvent.ACTION_CANCEL -> "u"
                (am == MotionEvent.ACTION_DOWN || am == MotionEvent.ACTION_POINTER_DOWN) && i == ai -> "d"
                (am == MotionEvent.ACTION_UP || am == MotionEvent.ACTION_POINTER_UP) && i == ai -> "u"
                else -> "m"
            }
            pts.put(JSONObject().put("id", ev.getPointerId(i).toString()).put("s", s)
                .put("x", n[0].toDouble()).put("y", n[1].toDouble()))
        }
        send(JSONObject().put("action", "touch").put("pts", pts))
    }

    // mouse (touchpad) mode
    private var mDownT = 0L
    private var mLastX = 0f
    private var mLastY = 0f
    private var mTravel = 0f
    private var mMaxF = 0
    private var mLastTapUp = 0L
    private var mPendingDrag = false
    private var mDragging = false
    private var mLongDone = false
    private var mTwoMode = 0           // 0 undecided, 1 scroll, 2 pinch
    private var mDist = 0f
    private var mPinchAbs = 0f
    private var mPanAbs = 0f
    private var accX = 0f
    private var accY = 0f
    private val longPress = Runnable {
        if (mMaxF == 1 && mTravel < Ui.dp(this, 10) && !mDragging) {
            mLongDone = true
            send(JSONObject().put("action", "click").put("button", "right"))
        }
    }

    private fun centroid(ev: MotionEvent): FloatArray {
        var x = 0f
        var y = 0f
        for (i in 0 until ev.pointerCount) {
            x += ev.getX(i)
            y += ev.getY(i)
        }
        return floatArrayOf(x / ev.pointerCount, y / ev.pointerCount)
    }

    private fun dist(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) 0f else Math.hypot((ev.getX(0) - ev.getX(1)).toDouble(), (ev.getY(0) - ev.getY(1)).toDouble()).toFloat()

    private fun flushMove() {
        val ix = accX.toInt()
        val iy = accY.toInt()
        if (ix == 0 && iy == 0) return
        accX -= ix
        accY -= iy
        if (!direct && !dexPadOn) {
            val sw = if (hostW > 0) hostW.toFloat() else (if (vp.cw > 0) vp.cw.toFloat() else 1920f)
            val sh = if (hostH > 0) hostH.toFloat() else (if (vp.ch > 0) vp.ch.toFloat() else 1080f)
            cursor.cx = (cursor.cx + ix / sw).coerceIn(0f, 1f)
            cursor.cy = (cursor.cy + iy / sh).coerceIn(0f, 1f)
            cursor.invalidate()
        }
        val ws = inputWs
        if (ws == null || !ws.send("m $ix $iy")) send(JSONObject().put("action", "move").put("dx", ix).put("dy", iy))
    }

    private fun mouseTouch(ev: MotionEvent) {
        val now = SystemClock.uptimeMillis()
        val c = centroid(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mDownT = now
                mLastX = c[0]
                mLastY = c[1]
                mTravel = 0f
                mMaxF = 1
                mLongDone = false
                mTwoMode = 0
                mPendingDrag = now - mLastTapUp < 300
                touchLayer.postDelayed(longPress, 550)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                mMaxF = maxOf(mMaxF, ev.pointerCount)
                touchLayer.removeCallbacks(longPress)
                mLastX = c[0]
                mLastY = c[1]
                mDist = dist(ev)
                mPinchAbs = 0f
                mPanAbs = 0f
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // re-anchor on the fingers that stay
                val rest = ArrayList<Int>()
                for (i in 0 until ev.pointerCount) if (i != ev.actionIndex) rest.add(i)
                var x = 0f
                var y = 0f
                for (i in rest) {
                    x += ev.getX(i)
                    y += ev.getY(i)
                }
                if (rest.isNotEmpty()) {
                    mLastX = x / rest.size
                    mLastY = y / rest.size
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = c[0] - mLastX
                val dy = c[1] - mLastY
                mLastX = c[0]
                mLastY = c[1]
                mTravel += Math.abs(dx) + Math.abs(dy)
                if (mTravel > Ui.dp(this, 10)) touchLayer.removeCallbacks(longPress)
                if (ev.pointerCount == 1) {
                    if (mPendingDrag && !mDragging && mTravel > Ui.dp(this, 4)) {
                        mDragging = true
                        send(JSONObject().put("action", "down").put("button", "left"))
                    }
                    val r = vp.rect()
                    val hostPx = if (hostW > 0) hostW.toFloat() else (if (vp.cw > 0) vp.cw * 1.5f else 1920f)
                    val k = Cfg.sens * hostPx / r.width().coerceAtLeast(1f)
                    // a little acceleration: slow = precise, fast = far
                    val speed = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    val acc = 1f + (speed / Ui.dp(this, 12)).coerceAtMost(1.5f)
                    accX += dx * k * acc
                    accY += dy * k * acc
                    if (now - lastMoveSent >= 12) {
                        lastMoveSent = now
                        flushMove()
                    }
                } else if (ev.pointerCount >= 2) {
                    val d = dist(ev)
                    val dd = d - mDist
                    mDist = d
                    if (mTwoMode == 0) {
                        mPinchAbs += Math.abs(dd)
                        mPanAbs += Math.abs(dx) + Math.abs(dy)
                        if (mPinchAbs > Ui.dp(this, 14) || mPanAbs > Ui.dp(this, 14)) mTwoMode = if (mPinchAbs > mPanAbs * 1.3f) 2 else 1
                    }
                    if (mTwoMode == 2 && d > 0 && d - dd > 0) {
                        vp.zoomBy(d / (d - dd), c[0], c[1])
                        vp.panX += dx
                        vp.panY += dy
                        applyTransform()
                    } else if (mTwoMode == 1) {
                        val r = vp.rect()
                        val sy = dy * 1000f / r.height().coerceAtLeast(1f)
                        val sx = -dx * 1000f / r.width().coerceAtLeast(1f)
                        send(JSONObject().put("action", "scroll").put("dy", sy.toDouble()).put("dx", sx.toDouble()))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchLayer.removeCallbacks(longPress)
                flushMove()
                val dur = now - mDownT
                val small = mTravel < Ui.dp(this, 14)
                when {
                    ev.actionMasked == MotionEvent.ACTION_CANCEL -> {
                        if (mDragging) send(JSONObject().put("action", "up").put("button", "left"))
                    }
                    mLongDone -> {}
                    mDragging -> send(JSONObject().put("action", "up").put("button", "left"))
                    mMaxF == 1 && small && dur < 420 -> {
                        if (dragLatched) {
                            toggleDragLatch()
                        } else {
                            send(JSONObject().put("action", "click").put("button", "left"))
                            mLastTapUp = now
                        }
                    }
                    mMaxF == 2 && small && dur < 420 -> send(JSONObject().put("action", "click").put("button", "right"))
                    mMaxF == 3 && small && dur < 420 -> global("back")
                }
                mDragging = false
                mPendingDrag = false
            }
        }
    }
}
