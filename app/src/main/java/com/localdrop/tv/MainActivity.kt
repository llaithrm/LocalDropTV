package com.localdrop.tv

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StrictMode
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        const val EXTRA_AUTO = "auto"
        const val EXTRA_TAB = "tab"
        const val TAB_DEVICES = 0
        const val TAB_CHAT = 1
        const val TAB_INBOX = 2
        const val TAB_HOST = 3
        const val TAB_SETTINGS = 4
        private const val REQ_PROJ = 11
        private const val REQ_STORAGE = 12
        private const val REQ_SEND = 13
        private const val REQ_QR = 14
        private const val REQ_SAVE_AS = 15
        private const val REQ_CHAT_FILE = 16
        private const val REQ_PHOTO_DIR = 17
        private const val REQ_VIDEO_DIR = 18
        private var activeRef: java.lang.ref.WeakReference<MainActivity>? = null

        fun activeInstance(): MainActivity? = activeRef?.get()

        fun urisFrom(data: Intent): List<Uri> {
            val out = ArrayList<Uri>()
            val cd = data.clipData
            if (cd != null) for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { out.add(it) }
            else data.data?.let { out.add(it) }
            return out
        }
    }

    private val bg = Executors.newCachedThreadPool()
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var headPills: LinearLayout
    private lateinit var headSub: TextView
    private val tabButtons = ArrayList<Button>()
    private var tab = TAB_DEVICES
    private var auto = false
    private var lastConfigWidth = 0
    private var pendingSaveItem: Db.Item? = null
    private var qrShownThisLaunch = false
    private var qrDlg: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeRef = java.lang.ref.WeakReference(this)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
        Cfg.init(this)
        BlackBox.init(this)
        Store.init(this)
        Db.init(this)
        StudioDb.init(this)
        DisplayController.init(this)
        AdbBridge.init(this)
        RootBridge.init(this)
        Screen.init(this)
        Input.init(this)
        QrOverlayManager.init(this)
        StudioOverlay.init(this)

        syncKeepScreenOnFlag()
        if (Cfg.serverEnabled && Cfg.autoStartOnLaunch) {
            ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        }
        if (((Cfg.useRoot && RootBridge.hasSuBinary()) || Cfg.adbAutoConnect) && !RootBridge.alive) {
            bg.execute {
                RootBridge.startIfNeeded(forceRetry = true)
                if (RootBridge.alive) Screen.ensureStartedForActiveDisplay(this)
                Ui.main.post { updateHeaderStatus(); if (tab == TAB_HOST) renderHostStatus() }
            }
        }
        auto = intent?.getBooleanExtra(EXTRA_AUTO, false) == true
        tab = intent?.getIntExtra(EXTRA_TAB, TAB_DEVICES) ?: TAB_DEVICES
        lastConfigWidth = resources.configuration.screenWidthDp
        buildShell()
        showTab(tab)
        if ((auto || Cfg.autoScreen) && !Screen.running && !RootBridge.alive) startScreen()
        if (!Cfg.firstLaunchDone) Cfg.firstLaunchDone = true
        handleLauncherShortcut(intent)
        if (!qrShownThisLaunch && Cfg.showQrOnLaunch) {
            qrShownThisLaunch = true
            Ui.main.postDelayed({ showQrPopupDialog() }, 350)
        }
    }

    fun syncKeepScreenOnFromDb() = syncKeepScreenOnFlag()

    private fun handleLauncherShortcut(i: Intent?) {
        when (i?.action) {
            "com.localdrop.tv.ACTION_KIOSK" -> CommandRouter.onCommand(this, "kiosk_start", org.json.JSONObject())
            "com.localdrop.tv.ACTION_BOARD" -> CommandRouter.onCommand(this, "show_board", org.json.JSONObject())
            "com.localdrop.tv.ACTION_QR" -> Ui.main.postDelayed({ showQrPopupDialog() }, 250)
        }
    }

    private fun syncKeepScreenOnFlag() {
        if (Cfg.keepScreenOn) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        StudioOverlay.syncKeepScreenOn()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            auto = true
            startScreen()
        }
        if (intent?.hasExtra(EXTRA_TAB) == true) showTab(intent.getIntExtra(EXTRA_TAB, TAB_DEVICES))
        handleLauncherShortcut(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.screenWidthDp != lastConfigWidth) {
            lastConfigWidth = newConfig.screenWidthDp
            buildShell()
            showTab(tab)
        } else {
            updateHeaderStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        activeRef = java.lang.ref.WeakReference(this)
        updateHeaderStatus()
        if (tab == TAB_HOST || tab == TAB_INBOX || tab == TAB_CHAT) showTab(tab)
        Ui.main.removeCallbacks(liveTicker)
        Ui.main.postDelayed(liveTicker, 1000)
    }

    override fun onPause() {
        super.onPause()
        Ui.main.removeCallbacks(liveTicker)
    }

    override fun onDestroy() {
        try { qrDlg?.dismiss() } catch (_: Exception) {}
        qrDlg = null
        if (activeRef?.get() === this) activeRef = null
        super.onDestroy()
    }

    fun showQrPopupDialog() {
        if (isFinishing) return
        if (qrDlg?.isShowing == true) return
        val box = Ui.vbox(this)
        box.gravity = Gravity.CENTER_HORIZONTAL
        val p = Ui.dp(this, 16)
        box.setPadding(p, p, p, p)

        val img = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            val pad = Ui.dp(this@MainActivity, 10)
            setPadding(pad, pad, pad, pad)
        }
        val urlTv = Ui.text(this, "", 15f, Ui.ACCENT, true).apply {
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }
        val modeTv = Ui.text(this, "", 12.5f, Ui.MUTED).apply {
            gravity = Gravity.CENTER
        }

        fun updateContent(lastUrl: Array<String>) {
            val ip = Util.ip()
            val port = Cfg.activePort
            val url = "http://$ip:$port"
            val st = DisplayController.state
            urlTv.text = "$url\nIP: $ip  ·  Port: $port"
            modeTv.text = "${st.mode.uppercase()} (D${st.displayId}: ${st.width}×${st.height})  ·  http://${Cfg.mdnsHost()}:$port"
            if (url != lastUrl[0]) {
                lastUrl[0] = url
                try {
                    val sz = Ui.dp(this, 200)
                    img.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, sz, sz))
                } catch (_: Exception) {
                }
            }
        }
        val lastUrl = arrayOf("")
        updateContent(lastUrl)

        box.addView(img, LinearLayout.LayoutParams(Ui.dp(this, 210), Ui.dp(this, 210)).apply {
            bottomMargin = Ui.dp(this@MainActivity, 10)
        })
        box.addView(urlTv)
        box.addView(modeTv)

        val sc = ScrollView(this).apply { addView(box) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("${Cfg.name} — رمز QR")
            .setView(sc)
            .setCancelable(true)
            .setPositiveButton("إغلاق") { d, _ -> d.dismiss() }
            .setNeutralButton("عرض على DeX") { _, _ ->
                val ext = Util.externalDisplay(this)
                if (ext != null) QrOverlayManager.launchQrActivityOnDisplay(this, ext.id)
                else Ui.toast(this, "لا توجد شاشة DeX خارجية متصلة")
            }
            .create()
        dlg.setCanceledOnTouchOutside(true)
        val refreshTick = object : Runnable {
            override fun run() {
                if (dlg.isShowing && !isFinishing) {
                    updateContent(lastUrl)
                    Ui.main.postDelayed(this, 1000)
                }
            }
        }
        dlg.setOnDismissListener {
            Ui.main.removeCallbacks(refreshTick)
            QrOverlayManager.hideDexOverlay()
            if (qrDlg === dlg) qrDlg = null
        }
        qrDlg = dlg
        dlg.show()
        Ui.main.postDelayed(refreshTick, 1000)
    }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)

    // ================================================================== responsive shell
    private fun buildShell() {
        tabButtons.clear()
        val wide = Ui.isWide(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL

        val head = Ui.hbox(this)
        head.setBackgroundColor(Ui.CARD)
        val hPad = Ui.dp(this, if (wide) 18 else 14)
        head.setPadding(hPad, Ui.dp(this, 10), hPad, Ui.dp(this, 10))
        val titleCol = Ui.vbox(this)
        titleCol.addView(Ui.text(this, s(R.string.app_name), if (wide) 20f else 18f, Ui.ACCENT, true))
        headSub = Ui.text(this, Cfg.name, 12f, Ui.MUTED)
        titleCol.addView(headSub)
        head.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headPills = Ui.hbox(this)
        head.addView(headPills)
        root.addView(head)

        val headLine = View(this)
        headLine.setBackgroundColor(Ui.BORDER)
        root.addView(headLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1).coerceAtLeast(1)))

        val body = LinearLayout(this)
        body.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        scroll = ScrollView(this)
        scroll.isFillViewport = true
        content = Ui.vbox(this, if (wide) 18 else 12)
        scroll.addView(content)

        val navContainer = LinearLayout(this)
        navContainer.setBackgroundColor(Ui.CARD)
        navContainer.orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (wide) navContainer.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10))

        val names = arrayOf(
            s(R.string.tab_devices),
            s(R.string.tab_chat),
            s(R.string.tab_inbox),
            s(R.string.tab_host),
            s(R.string.tab_settings),
        )
        for ((i, n) in names.withIndex()) {
            val b = Button(this)
            b.text = n
            b.isAllCaps = false
            b.textSize = if (wide) 14f else 11.5f
            b.setTextColor(Color.WHITE)
            b.minWidth = 0
            b.minimumWidth = 0
            b.setPadding(Ui.dp(this, if (wide) 12 else 4), Ui.dp(this, 8), Ui.dp(this, if (wide) 12 else 4), Ui.dp(this, 8))
            if (wide) b.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            b.setOnClickListener { showTab(i) }
            val lp = if (wide) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 46)).also {
                    it.setMargins(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
                }
            } else {
                LinearLayout.LayoutParams(0, Ui.dp(this, 54), 1f).also {
                    it.setMargins(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4))
                }
            }
            navContainer.addView(b, lp)
            tabButtons.add(b)
        }

        if (wide) {
            val railW = Ui.dp(this, if (Ui.isDesktop(this)) 200 else 170)
            body.addView(navContainer, LinearLayout.LayoutParams(railW, ViewGroup.LayoutParams.MATCH_PARENT))
            val vDiv = View(this)
            vDiv.setBackgroundColor(Ui.BORDER)
            body.addView(vDiv, LinearLayout.LayoutParams(Ui.dp(this, 1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT))
            body.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            body.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            val hDiv = View(this)
            hDiv.setBackgroundColor(Ui.BORDER)
            body.addView(hDiv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1).coerceAtLeast(1)))
            body.addView(navContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        updateHeaderStatus()
    }

    private fun updateHeaderStatus() {
        if (!::headPills.isInitialized) return
        val st = DisplayController.state
        headSub.text = "${Cfg.name}  ·  http://${Util.ip()}:${Cfg.activePort}  ·  Clients: ${ServerService.wsClientsCount}"
        headPills.removeAllViews()
        val dex = st.mode == "dex"
        fun addPill(label: String, bg: Int, fg: Int, stroke: Int) {
            val p = Ui.pill(this, label, bg, fg, stroke)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginStart = Ui.dp(this, 6)
            headPills.addView(p, lp)
        }
        addPill(
            "${st.mode.uppercase()} D${st.displayId}",
            if (dex) Ui.ACCENT_DIM else Ui.CARD2,
            if (dex) Ui.ACCENT else Ui.MUTED,
            if (dex) Ui.ACCENT else Ui.BORDER,
        )
        addPill(
            if (Screen.running) "📺 ${st.width}×${st.height}" else "📺 متوقف",
            if (Screen.running) Ui.GREEN_DIM else Ui.CARD2,
            if (Screen.running) Ui.GREEN else Ui.MUTED,
            if (Screen.running) Ui.GREEN else Ui.BORDER,
        )
        addPill(
            when {
                RootBridge.alive && RootBridge.supportsDisplayId -> "⚡ Root + D${st.displayId}"
                Input.available -> "👆 Accessibility"
                else -> "⚠️ التحكم"
            },
            if (Input.available) Ui.GREEN_DIM else Ui.RED_DIM,
            if (Input.available) Ui.GREEN else Ui.RED,
            if (Input.available) Ui.GREEN else Ui.RED,
        )
    }

    private fun updateTabBadges() {
        val unseen = try { Db.unseen() } catch (_: Exception) { 0 }
        if (tabButtons.size > TAB_INBOX) {
            tabButtons[TAB_INBOX].text = s(R.string.tab_inbox) + if (unseen > 0 && tab != TAB_INBOX) " ($unseen)" else ""
        }
    }

    private fun showTab(t: Int) {
        tab = t
        for ((i, b) in tabButtons.withIndex()) {
            val sel = i == t
            b.setTextColor(if (sel) Color.WHITE else Ui.MUTED)
            b.background = if (sel) Ui.round(Ui.ACCENT_DIM, Ui.dp(this, 10).toFloat(), 1, Ui.ACCENT) else null
        }
        updateTabBadges()
        content.removeAllViews()
        when (t) {
            TAB_DEVICES -> devicesTab()
            TAB_CHAT -> chatTab()
            TAB_INBOX -> inboxTab()
            TAB_HOST -> hostTab()
            TAB_SETTINGS -> settingsTab()
        }
        scroll.scrollTo(0, 0)
    }

    // ================================================================== devices
    private val found = ConcurrentHashMap<String, Host>()
    private var scanning = false
    private var scannedOnce = false
    private lateinit var devList: LinearLayout
    private lateinit var scanStatus: TextView
    private var sendTarget: Host? = null

    private fun devicesTab() {
        val bar = Ui.card(this, 10)
        val row = Ui.hbox(this)
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_scan), Ui.ACCENT) { scan() }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_qr), Ui.CARD2) { scanQr() }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_manual), Ui.CARD2) { manual() }))
        bar.addView(row)
        scanStatus = Ui.text(this, "", 12f, Ui.MUTED)
        bar.addView(scanStatus)
        content.addView(bar)

        devList = Ui.vbox(this)
        content.addView(devList)
        for (h in Net.loadSaved()) if (!found.containsKey(h.key)) found[h.key] = h
        renderDevices()
        if (!scannedOnce) scan()
    }

    private fun renderDevices() {
        if (!::devList.isInitialized || tab != TAB_DEVICES) return
        devList.removeAllViews()
        val list = found.values.sortedWith(compareByDescending<Host> { it.online }.thenBy { it.name })
        if (list.isEmpty()) {
            val empty = Ui.card(this, 16)
            empty.addView(Ui.text(this, s(R.string.dev_none), 14f, Ui.MUTED))
            devList.addView(empty)
            return
        }
        devList.addView(Ui.grid2(this, list.map { deviceCard(it) }))
    }

    private fun deviceCard(h: Host): View {
        val c = Ui.card(this, 14, if (h.online) Ui.BORDER else Ui.CARD2)
        val top = Ui.hbox(this)
        val icon = if (h.platform == "android") "\uD83D\uDCF1" else "\uD83D\uDCBB"
        top.addView(Ui.text(this, "$icon  ${h.name}", 16f, if (h.online) Ui.TEXT else Ui.MUTED, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Ui.pill(
            this,
            if (h.online) "متصل" else s(R.string.dev_offline),
            if (h.online) Ui.GREEN_DIM else Ui.CARD2,
            if (h.online) Ui.GREEN else Ui.MUTED,
            if (h.online) Ui.GREEN else Ui.BORDER,
        ))
        c.addView(top)
        c.addView(Ui.text(this, "${h.ip}:${h.port}", 12f, Ui.MUTED))

        if (h.online) {
            val badges = Ui.hbox(this)
            badges.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4))
            val scr = Ui.pill(
                this,
                if (h.screen) "✓ " + s(R.string.dev_screen_on) else s(R.string.dev_screen_off),
                if (h.screen) Ui.GREEN_DIM else Ui.CARD2,
                if (h.screen) Ui.GREEN else Ui.MUTED,
            )
            badges.addView(scr)
            val inp = Ui.pill(
                this,
                if (h.input) "✓ " + s(R.string.dev_input_on) else "⚠ " + s(R.string.dev_input_off),
                if (h.input) Ui.GREEN_DIM else Ui.AMBER_DIM,
                if (h.input) Ui.GREEN else Ui.AMBER,
            )
            badges.addView(inp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.marginStart = Ui.dp(this, 6)
            })
            if (h.auth) {
                badges.addView(Ui.pill(this, "🔒", Ui.CARD2, Ui.AMBER),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                        it.marginStart = Ui.dp(this, 6)
                    })
            }
            c.addView(badges)
        }

        val row = Ui.hbox(this)
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_control), Ui.ACCENT) { openControl(h) }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_files), Ui.CARD2) { pickFilesFor(h) }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_text), Ui.CARD2) { sendTextTo(h) }))
        c.addView(row)

        c.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(h.name)
                .setItems(arrayOf(s(R.string.dev_forget), s(R.string.dev_clip))) { _, w ->
                    if (w == 0) {
                        Net.forget(h)
                        found.remove(h.key)
                        renderDevices()
                    } else sendClipTo(h)
                }.show()
            true
        }
        return c
    }

    private fun scan() {
        if (scanning) return
        scanning = true
        scannedOnce = true
        if (::scanStatus.isInitialized) scanStatus.text = s(R.string.dev_scanning)
        bg.execute {
            for (h in Net.loadSaved()) {
                val p = Net.ping(h.ip, h.port, 900)
                if (p != null) found[p.key] = p else found[h.key]?.online = false
            }
            Ui.main.post { renderDevices() }
            Net.scan(Cfg.PORT) { h ->
                found[h.key] = h
                Ui.main.post { renderDevices() }
            }
            scanning = false
            Ui.main.post {
                if (::scanStatus.isInitialized) scanStatus.text = s(R.string.dev_scan_done, found.values.count { it.online })
                renderDevices()
            }
        }
    }

    private fun openControl(h: Host) {
        startActivity(Intent(this, ControlActivity::class.java)
            .putExtra(ControlActivity.EXTRA_IP, h.ip)
            .putExtra(ControlActivity.EXTRA_PORT, h.port)
            .putExtra(ControlActivity.EXTRA_NAME, h.name))
    }

    private fun addByAddress(text: String, open: Boolean) {
        var t = text.trim()
        t = t.removePrefix("http://").removePrefix("https://").removePrefix("localdrop://")
        t = t.substringBefore('/').substringBefore('?')
        val ip = t.substringBefore(':')
        val port = t.substringAfter(':', "").toIntOrNull() ?: Cfg.PORT
        if (ip.isEmpty()) return
        bg.execute {
            val h = Net.ping(ip, port, 3000)
            Ui.main.post {
                if (h == null) {
                    Ui.toast(this, s(R.string.dev_not_found, "$ip:$port"))
                } else {
                    found[h.key] = h
                    Net.remember(h)
                    showTab(TAB_DEVICES)
                    if (open) openControl(h)
                }
            }
        }
    }

    private fun manual() {
        Ui.prompt(this, s(R.string.dev_manual), "192.168.1.20:8765", false) { addByAddress(it, false) }
    }

    private fun scanQr() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, QrScanActivity::class.java), REQ_QR)
        } catch (e: Exception) {
            Ui.toast(this, e.localizedMessage ?: e.toString())
        }
    }

    private fun pickFilesFor(h: Host) {
        sendTarget = h
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = "*/*"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(i, s(R.string.dev_files)), REQ_SEND)
        } catch (_: Exception) {
        }
    }

    private fun sendTextTo(h: Host) {
        Ui.multiPrompt(this, s(R.string.dev_text) + " \u2192 " + h.name, s(R.string.ctl_type_here)) { t ->
            if (t.isNotBlank()) bg.execute {
                val ok = ensureAccess(h) && Net.sendText(h, t)
                if (ok) Db.addText(t, h.name, h.ip, "out")
                Ui.toast(this, s(if (ok) R.string.sent_ok else R.string.send_failed))
            }
        }
    }

    private fun sendClipTo(h: Host) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        if (t.isEmpty()) {
            Ui.toast(this, s(R.string.clip_empty))
            return
        }
        bg.execute {
            val ok = ensureAccess(h) && Net.sendClipboard(h, t, false)
            Ui.toast(this, s(if (ok) R.string.sent_ok else R.string.send_failed))
        }
    }

    /** Background thread: asks for the password (once) if the device has one. */
    private fun ensureAccess(h: Host): Boolean {
        if (Net.checkAccess(h)) return true
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = false
        Ui.main.post {
            Ui.prompt(this, s(R.string.ctl_password_title, h.name), s(R.string.password_hint), true) { pw ->
                bg.execute {
                    result = Net.login(h, pw)
                    latch.countDown()
                }
            }
        }
        latch.await(120, java.util.concurrent.TimeUnit.SECONDS)
        if (!result) Ui.toast(this, s(R.string.wrong_password))
        return result
    }

    // ================================================================== chat
    private var chatTargetHost: Host? = null
    private var chatReplyTo: Store.ChatEntry? = null
    private lateinit var chatList: LinearLayout
    private lateinit var chatTargetBtn: Button
    private lateinit var chatReplyBar: LinearLayout
    private lateinit var chatReplyTxt: TextView
    private var lastChatSeq = -1
    private val chatTimeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private fun chatTab() {
        val topCard = Ui.card(this, 10)
        val topRow = Ui.hbox(this)
        topRow.addView(Ui.text(this, s(R.string.chat_target_label), 13f, Ui.MUTED, true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.marginEnd = Ui.dp(this, 8)
            })
        val targetLabel = chatTargetHost?.let { "${it.name} (${it.ip})" } ?: s(R.string.chat_target_all)
        chatTargetBtn = Ui.button(this, targetLabel, Ui.CARD2) { pickChatTarget() }
        topRow.addView(chatTargetBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topCard.addView(topRow)
        content.addView(topCard)

        chatList = Ui.vbox(this)
        content.addView(chatList)

        val composer = Ui.card(this, 10)
        chatReplyBar = Ui.hbox(this)
        chatReplyBar.background = Ui.round(Ui.INPUT_BG, Ui.dp(this, 8).toFloat(), 1, Ui.ACCENT)
        chatReplyBar.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6))
        chatReplyTxt = Ui.text(this, "", 12f, Ui.ACCENT)
        chatReplyBar.addView(chatReplyTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chatReplyBar.addView(Ui.button(this, "\u2715", Ui.CARD2) {
            chatReplyTo = null
            chatReplyBar.visibility = View.GONE
        })
        chatReplyBar.visibility = View.GONE
        composer.addView(chatReplyBar)

        val msgInput = Ui.inputField(this, s(R.string.chat_hint), "", false, false)
        msgInput.maxLines = 4
        msgInput.minLines = 1
        composer.addView(msgInput)

        val actions = Ui.hbox(this)
        actions.addView(Ui.weight(Ui.button(this, s(R.string.chat_attach), Ui.CARD2) {
            val i = Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent.createChooser(i, s(R.string.chat_attach)), REQ_CHAT_FILE)
            } catch (_: Exception) {
            }
        }))
        actions.addView(Ui.weight(Ui.button(this, s(R.string.chat_send), Ui.ACCENT) {
            val txt = msgInput.text.toString().trim()
            if (txt.isEmpty()) return@button
            msgInput.setText("")
            sendChatMessage(txt)
        }))
        composer.addView(actions)
        content.addView(composer)

        lastChatSeq = -1
        renderChat()
    }

    private fun pickChatTarget() {
        val online = found.values.sortedWith(compareByDescending<Host> { it.online }.thenBy { it.name })
        val items = ArrayList<String>()
        items.add(s(R.string.chat_target_all))
        for (h in online) items.add((if (h.online) "\uD83D\uDFE2 " else "\u26AA ") + "${h.name} (${h.ip})")
        AlertDialog.Builder(this)
            .setTitle(R.string.chat_target_label)
            .setItems(items.toTypedArray()) { _, w ->
                chatTargetHost = if (w == 0) null else online[w - 1]
                if (::chatTargetBtn.isInitialized) {
                    chatTargetBtn.text = chatTargetHost?.let { "${it.name} (${it.ip})" } ?: s(R.string.chat_target_all)
                }
            }
            .show()
    }

    private fun sendChatMessage(txt: String) {
        val target = chatTargetHost
        val replyId = chatReplyTo?.id
        chatReplyTo = null
        if (::chatReplyBar.isInitialized) chatReplyBar.visibility = View.GONE
        if (target == null) {
            Store.addMsg(Store.HOST_CID, "all", txt, replyId, "")
            Db.addText(txt, Cfg.name, "127.0.0.1", "out")
            renderChat()
        } else {
            bg.execute {
                val ok = ensureAccess(target) && Net.sendText(target, txt)
                if (ok) {
                    Db.addText(txt, target.name, target.ip, "out")
                    Store.addMsg(Store.HOST_CID, "all", "-> ${target.name}: $txt", null, "")
                }
                Ui.toast(this, s(if (ok) R.string.sent_ok else R.string.send_failed))
                Ui.main.post { renderChat() }
            }
        }
    }

    private fun handleChatAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val target = chatTargetHost
        if (target != null) {
            bg.execute {
                if (ensureAccess(target)) {
                    Transfer.sendFiles(this, target, uris) { okCount ->
                        if (okCount > 0) {
                            Store.addMsg(Store.HOST_CID, "all", "تم إرسال $okCount ملف إلى ${target.name}", null, "")
                            renderChat()
                        }
                    }
                }
            }
            return
        }
        // Local LAN chat: copy into Store.folder so connected browsers/devices can download immediately
        bg.execute {
            var count = 0
            for (u in uris) {
                try {
                    val rawName = Store.cleanName(Net.nameOf(this, u).first)
                    val dst = Store.uniqueFile(rawName)
                    contentResolver.openInputStream(u)?.use { ins ->
                        FileOutputStream(dst).use { out -> ins.copyTo(out, 256 * 1024) }
                    }
                    if (dst.isFile) {
                        Store.setMeta(dst.name, Store.HOST_CID, "all")
                        Store.addMsg(Store.HOST_CID, "all", dst.name, null, dst.name)
                        Db.addFile(dst, Cfg.name, "127.0.0.1", "out")
                        count++
                    }
                } catch (_: Exception) {
                }
            }
            Ui.main.post {
                if (count > 0) Ui.toast(this, s(R.string.sent_ok))
                renderChat()
            }
        }
    }

    private fun renderChat() {
        if (!::chatList.isInitialized || tab != TAB_CHAT) return
        lastChatSeq = Store.msgSeq
        chatList.removeAllViews()
        val entries = Store.chatSnapshot()
        if (entries.isEmpty()) {
            val empty = Ui.card(this, 16)
            empty.addView(Ui.text(this, s(R.string.chat_empty), 14f, Ui.MUTED))
            chatList.addView(empty)
            return
        }
        for (e in entries.takeLast(80)) {
            chatList.addView(chatBubble(e))
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun chatBubble(e: Store.ChatEntry): View {
        val stroke = if (e.isHost) Ui.ACCENT else Ui.BORDER
        val c = Ui.card(this, 12, stroke)
        if (e.isHost) c.background = Ui.round(Color.rgb(16, 36, 54), Ui.dp(this, 14).toFloat(), 1, Ui.ACCENT)

        val head = Ui.hbox(this)
        val senderColor = try { Color.parseColor(e.senderColor) } catch (_: Exception) { Ui.ACCENT }
        head.addView(Ui.text(this, "${e.senderIcon}  ${e.senderName}", 13f, senderColor, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, chatTimeFmt.format(Date(e.ts)), 11f, Ui.MUTED))
        c.addView(head)

        if (!e.replyBody.isNullOrEmpty()) {
            val rep = Ui.text(this, "↩ ${e.replyBody}", 12f, Ui.MUTED)
            rep.background = Ui.round(Ui.INPUT_BG, Ui.dp(this, 8).toFloat())
            rep.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4))
            c.addView(rep)
        }

        if (e.text.isNotEmpty() && e.text != e.fileName) {
            val body = Ui.text(this, e.text, 14f, Ui.TEXT)
            body.setTextIsSelectable(true)
            c.addView(body)
        }

        if (e.fileName.isNotEmpty()) {
            val f = File(Store.folder, e.fileName)
            val fBtn = Ui.button(this, "📎 ${e.fileName} (${Ui.size(f.length())})  ·  ${s(R.string.chat_open_file)}", Ui.CARD2) {
                val (cat, _) = Store.classify(f.name)
                val tempItem = Db.Item(0, "file", if (e.isHost) "out" else "in", f.name, f.absolutePath, f.length(), Store.mime(f.name), cat, e.senderName, "", e.ts, "", true)
                FileOps.previewItem(this, tempItem, bg, { found.values.toList() }, { ensureAccess(it) }, { startSaveAs(it) }, { renderChat() })
            }
            c.addView(Ui.full(fBtn, 4))
        }

        c.setOnLongClickListener {
            val opts = arrayOf(s(R.string.copy), s(R.string.chat_reply_to, e.senderName))
            AlertDialog.Builder(this).setItems(opts) { _, w ->
                if (w == 0) FileOps.copyText(this, e.text)
                else {
                    chatReplyTo = e
                    if (::chatReplyBar.isInitialized) {
                        chatReplyTxt.text = s(R.string.chat_reply_to, "${e.senderName}: ${e.text.take(40)}")
                        chatReplyBar.visibility = View.VISIBLE
                    }
                }
            }.show()
            true
        }
        return c
    }

    // ================================================================== inbox / files
    private var inboxCat = "all"
    private var inboxSearch = ""
    private lateinit var inboxList: LinearLayout
    private val thumbs = HashMap<String, Bitmap?>()
    private val timeFmt = SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.US)
    private var lastDbSeq = -1

    private val cats = arrayOf(
        "all" to R.string.cat_all, "image" to R.string.cat_image, "video" to R.string.cat_video,
        "audio" to R.string.cat_audio, "document" to R.string.cat_document, "app" to R.string.cat_app,
        "archive" to R.string.cat_archive, "text" to R.string.cat_text, "other" to R.string.cat_other, "out" to R.string.cat_out,
    )

    private fun catIcon(c: String): String = when (c) {
        "image" -> "\uD83D\uDDBC\uFE0F"
        "video" -> "\uD83C\uDFAC"
        "audio" -> "\uD83C\uDFB5"
        "document" -> "\uD83D\uDCC4"
        "app" -> "\uD83D\uDCE6"
        "archive" -> "\uD83D\uDDDC\uFE0F"
        "text" -> "\uD83D\uDCAC"
        else -> "\uD83D\uDCC1"
    }

    private fun inboxTab() {
        bg.execute { Db.markAllSeen(); Ui.main.post { updateTabBadges() } }
        val counts = try { Db.counts() } catch (_: Exception) { emptyMap() }
        val chips = Ui.hbox(this)
        for ((key, label) in cats) {
            val n = counts[key] ?: 0
            if (key != "all" && key != "out" && n == 0) continue
            val sel = key == inboxCat
            val b = Ui.button(this, s(label) + " ($n)", if (sel) Ui.ACCENT else Ui.CARD2, if (sel) Ui.ACCENT else Ui.BORDER) {
                inboxCat = key
                showTab(TAB_INBOX)
            }
            b.textSize = 12.5f
            chips.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0)
            })
        }
        val hs = HorizontalScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        hs.addView(chips)
        content.addView(hs)

        val topBox = Ui.card(this, 10)
        val searchRow = Ui.hbox(this)
        val search = Ui.inputField(this, s(R.string.inbox_search), inboxSearch, false, true)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                inboxSearch = e?.toString() ?: ""
                renderInbox()
            }
        })
        searchRow.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
            it.marginEnd = Ui.dp(this, 8)
        })
        searchRow.addView(Ui.button(this, s(R.string.dev_files), Ui.ACCENT) {
            FileOps.pickHost(this, found.values.toList()) { h -> pickFilesFor(h) }
        })
        topBox.addView(searchRow)
        topBox.addView(Ui.text(this, s(R.string.inbox_folder, Store.folder.absolutePath), 11.5f, Ui.MUTED))
        content.addView(topBox)

        inboxList = Ui.vbox(this)
        content.addView(inboxList)
        lastDbSeq = Db.seq
        renderInbox()
    }

    private fun renderInbox() {
        if (!::inboxList.isInitialized || tab != TAB_INBOX) return
        lastDbSeq = Db.seq
        inboxList.removeAllViews()
        val items = try { Db.list(inboxCat, inboxSearch) } catch (_: Exception) { emptyList() }
        if (items.isEmpty()) {
            val empty = Ui.card(this, 16)
            empty.addView(Ui.text(this, s(R.string.inbox_empty), 14f, Ui.MUTED))
            inboxList.addView(empty)
            return
        }
        inboxList.addView(Ui.grid2(this, items.map { itemRow(it) }))
    }

    private fun itemRow(item: Db.Item): View {
        val card = Ui.card(this, 12)
        val row = Ui.hbox(this)

        val iv = ImageView(this)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        val sz = Ui.dp(this, 54)
        val iconBox = FrameLayout(this)
        iconBox.background = Ui.round(Ui.INPUT_BG, Ui.dp(this, 10).toFloat(), 1, Ui.BORDER)
        val emoji = Ui.text(this, catIcon(item.category), 24f)
        emoji.gravity = Gravity.CENTER
        iconBox.addView(emoji, FrameLayout.LayoutParams(sz, sz))
        iconBox.addView(iv, FrameLayout.LayoutParams(sz, sz))
        if (item.category == "video") {
            val playBadge = Ui.text(this, "▶", 12f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                setBackgroundColor(Color.argb(150, 0, 0, 0))
                setPadding(Ui.dp(this@MainActivity, 5), 0, Ui.dp(this@MainActivity, 5), 0)
            }
            iconBox.addView(playBadge, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        }
        row.addView(iconBox, LinearLayout.LayoutParams(sz, sz))
        if ((item.category == "image" || item.category == "video") && item.path.isNotEmpty()) loadThumb(item.path, iv)

        val col = Ui.vbox(this)
        col.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 4), 0)
        val title = if (item.kind == "text") item.text.take(120) else item.name
        val t = Ui.text(this, title, 14.5f, Ui.TEXT, true)
        t.maxLines = 2
        col.addView(t)
        val meta = StringBuilder()
        meta.append(if (item.dir == "out") "\u2192 " else "\u2190 ").append(item.sender)
        if (item.kind == "file") meta.append("  \u00B7  ").append(Ui.size(item.size))
        meta.append("  \u00B7  ").append(timeFmt.format(Date(item.ts)))
        col.addView(Ui.text(this, meta, 11.5f, Ui.MUTED))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)

        val actions = Ui.hbox(this)
        actions.setPadding(0, Ui.dp(this, 8), 0, 0)
        val openPreview = {
            FileOps.previewItem(this, item, bg, { found.values.toList() }, { ensureAccess(it) }, { startSaveAs(it) }, { renderInbox() })
        }
        actions.addView(Ui.weight(Ui.button(this, s(R.string.preview), Ui.CARD2) { openPreview() }))
        if (item.kind == "file" && item.path.isNotEmpty() && File(item.path).isFile) {
            val f = File(item.path)
            actions.addView(Ui.weight(Ui.button(this, "نقل", Ui.CARD2) {
                FileOps.moveDialog(this, item, bg, { startSaveAs(it) }, { renderInbox() })
            }))
            actions.addView(Ui.weight(Ui.button(this, "إرسال", Ui.CARD2) {
                FileOps.sendFileToDevice(this, f, bg, found.values.toList()) { ensureAccess(it) }
            }))
        } else if (item.kind == "text") {
            actions.addView(Ui.weight(Ui.button(this, s(R.string.copy), Ui.CARD2) { FileOps.copyText(this, item.text) }))
        }
        actions.addView(Ui.button(this, "\u22EF", Ui.CARD2) {
            FileOps.itemMenu(this, item, bg, { found.values.toList() }, { ensureAccess(it) }, { startSaveAs(it) }, { renderInbox() })
        })
        card.addView(actions)

        card.setOnClickListener { openPreview() }
        card.setOnLongClickListener {
            FileOps.itemMenu(this, item, bg, { found.values.toList() }, { ensureAccess(it) }, { startSaveAs(it) }, { renderInbox() })
            true
        }
        return card
    }

    private fun startSaveAs(item: Db.Item) {
        val f = File(item.path)
        if (!f.isFile) {
            Ui.toast(this, s(R.string.inbox_missing))
            return
        }
        pendingSaveItem = item
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(item.mime.ifEmpty { Store.mime(f.name) })
            .putExtra(Intent.EXTRA_TITLE, f.name)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_SAVE_AS)
        } catch (_: Exception) {
            pendingSaveItem = null
            Ui.toast(this, s(R.string.move_failed))
        }
    }

    private fun loadThumb(path: String, iv: ImageView) {
        if (thumbs.containsKey(path)) {
            thumbs[path]?.let { iv.setImageBitmap(it) }
            return
        }
        bg.execute {
            val bytes = Store.thumbnailBytes(this, File(path))
            val b = if (bytes != null) try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (_: Exception) { null } else null
            Ui.main.post {
                thumbs[path] = b
                if (b != null) iv.setImageBitmap(b)
            }
        }
    }

    // ================================================================== this device (host)
    private lateinit var hostStatus: LinearLayout
    private lateinit var diag: TextView

    private fun hostTab() {
        val ip = Util.ip()
        val url = "http://$ip:${Cfg.activePort}"
        val qrCard = Ui.card(this, 16)
        qrCard.gravity = Gravity.CENTER_HORIZONTAL
        qrCard.addView(Ui.text(this, Cfg.name, 19f, Ui.TEXT, true))
        val qr = ImageView(this)
        try {
            val size = Ui.dp(this, 200)
            qr.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, size, size))
            qr.setBackgroundColor(Color.WHITE)
            val p = Ui.dp(this, 8)
            qr.setPadding(p, p, p, p)
        } catch (_: Exception) {
        }
        qrCard.addView(qr, LinearLayout.LayoutParams(Ui.dp(this, 216), Ui.dp(this, 216)).also {
            it.gravity = Gravity.CENTER_HORIZONTAL
            it.setMargins(0, Ui.dp(this, 8), 0, Ui.dp(this, 8))
        })
        qrCard.addView(Ui.text(this, s(R.string.host_qr_hint), 12.5f, Ui.MUTED).also { it.gravity = Gravity.CENTER })
        val addr = Ui.text(this, "$url\nhttp://${Cfg.mdnsHost()}:${Cfg.activePort}", 14f, Ui.ACCENT, true)
        addr.gravity = Gravity.CENTER
        addr.setTextIsSelectable(true)
        qrCard.addView(addr)
        qrCard.addView(Ui.full(Ui.button(this, "Show QR (Phone + DeX TV)", Ui.ACCENT) {
            QrOverlayManager.showEverywhere(this)
        }, 8))
        if (Cfg.password.isNotEmpty()) {
            qrCard.addView(Ui.pill(this, "\uD83D\uDD12 " + s(R.string.host_has_password), Ui.AMBER_DIM, Ui.AMBER))
        }

        hostStatus = Ui.vbox(this)
        diag = Ui.text(this, "", 12f, Ui.MUTED)

        if (Ui.isWide(this)) {
            val split = Ui.hbox(this)
            split.gravity = Gravity.TOP
            val rightCol = Ui.vbox(this)
            rightCol.addView(hostStatus)
            rightCol.addView(diag)
            split.addView(qrCard, LinearLayout.LayoutParams(Ui.dp(this, 310), ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.marginEnd = Ui.dp(this, 12)
            })
            split.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            content.addView(split)
        } else {
            content.addView(qrCard)
            content.addView(hostStatus)
            content.addView(diag)
        }
        renderHostStatus()
    }

    private fun accEnabledInSettings(): Boolean {
        val v = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, InputService::class.java)
        return v.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun storageOk(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT >= 23 -> checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else -> true
    }

    private fun batteryOk(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun statusRow(ok: Boolean, title: String, detail: String, action: String?, onAction: () -> Unit) {
        val c = Ui.card(this, 12, if (ok) Ui.BORDER else Ui.AMBER)
        val top = Ui.hbox(this)
        top.addView(Ui.text(this, if (ok) "\u2705" else "\u274C", 17f))
        top.addView(Ui.text(this, "  $title", 15f, Ui.TEXT, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) top.addView(Ui.button(this, action, if (ok) Ui.CARD2 else Ui.ACCENT, onClick = onAction))
        c.addView(top)
        if (detail.isNotEmpty()) c.addView(Ui.text(this, detail, 12.5f, if (ok) Ui.MUTED else Ui.AMBER))
        hostStatus.addView(c)
    }

    private fun displaySummary(): String {
        val st = DisplayController.state
        val all = Util.displays(this)
        val listTxt = all.joinToString("  |  ") {
            val tag = if (it.isDefault) "Phone" else "DeX/Ext #${it.id}"
            "$tag (${it.width}×${it.height})"
        }
        return "Mode: ${st.mode.uppercase()}  ·  ActiveDisplay: ${st.displayId} (${st.width}×${st.height})\nDisplays: $listTxt\nControl Mode: ${Cfg.controlMode}"
    }

    private fun overlayOk(): Boolean = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)

    private fun openOverlaySettings() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        } catch (_: Exception) {
        }
    }

    private fun pickDisplayDialog(restartCapture: Boolean) {
        val opts = arrayOf(
            "Auto (DeX Display 1 if connected, else Phone 0)" to Cfg.MODE_AUTO,
            "Force Phone (Display 0)" to Cfg.MODE_PHONE,
            "Force DeX / External Display" to Cfg.MODE_DEX,
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.set_target_disp)
            .setItems(opts.map { it.first }.toTypedArray()) { _, w ->
                Cfg.controlMode = opts[w].second
                DisplayController.refresh(forceNotify = true)
                ServerService.broadcastStatus()
                updateHeaderStatus()
                if (tab == TAB_HOST) renderHostStatus()
                if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS)
                if (restartCapture && Screen.mode == "media_projection") startScreen()
            }
            .show()
    }

    private fun renderHostStatus() {
        if (!::hostStatus.isInitialized || tab != TAB_HOST) return
        hostStatus.removeAllViews()
        val st = DisplayController.state
        val server = ServerService.http?.running == true
        val srvDetail = if (server) {
            "http://${Util.ip()}:${Cfg.activePort}  ·  Clients: ${ServerService.wsClientsCount}"
        } else {
            ServerService.http?.error ?: Cfg.lastError.ifEmpty { "Stopped" }
        }
        statusRow(server, s(R.string.st_server), srvDetail,
            s(if (server) R.string.stop else R.string.start)) {
            if (server) {
                Cfg.serverEnabled = false
                Screen.stop()
                startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
            } else {
                Cfg.serverEnabled = true
                ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
            }
            Ui.main.postDelayed({ renderHostStatus() }, 600)
        }

        val capDetail = when {
            Screen.running -> "${Screen.mode} on Display ${Screen.captureDisplayId} (${Screen.realW}×${Screen.realH})"
            Screen.revoked -> "MediaProjection revoked — tap Start to re-grant"
            else -> s(R.string.st_screen_detail_off)
        }
        statusRow(Screen.running, s(R.string.st_screen), capDetail,
            s(if (Screen.running) R.string.stop else R.string.start)) {
            if (Screen.running) Screen.stop() else startScreen()
            Ui.main.postDelayed({ renderHostStatus() }, 600)
        }

        statusRow(true, s(R.string.st_display), displaySummary(), s(R.string.st_display_choose)) {
            pickDisplayDialog(restartCapture = Screen.running)
        }

        val rootDetail = when {
            RootBridge.alive -> "${RootBridge.privMode} uid=${RootBridge.uid}  ·  setDisplayId=${RootBridge.supportsDisplayId}  ·  SurfaceControl=${RootBridge.supportsSurfaceControl}"
            AdbBridge.connected -> "ADB connected (${Cfg.adbHost}:${Cfg.adbPort}) — tap Retry to launch D3 companion"
            !RootBridge.hasSuBinary() -> "Non-rooted device · Optional: connect ADB TCP (${Cfg.adbHost}:${Cfg.adbPort}) in Settings"
            else -> "Not connected (${RootBridge.lastError.ifEmpty { "tap Retry" }})"
        }
        statusRow(RootBridge.alive, "Privileged Engine (Root / ADB)", rootDetail, "Retry") {
            bg.execute {
                RootBridge.startIfNeeded(forceRetry = true)
                if (RootBridge.alive) Screen.ensureStartedForActiveDisplay(this)
                Ui.main.post { renderHostStatus(); updateHeaderStatus() }
            }
        }

        val accSet = accEnabledInSettings()
        val accDetail = when {
            InputService.inst != null -> "Accessibility active (Display 0 + DeX Pad + Keys)"
            accSet -> s(R.string.st_input_detail_stuck)
            else -> s(R.string.st_input_detail_off)
        }
        statusRow(InputService.inst != null, s(R.string.st_input), accDetail, s(R.string.open_settings)) {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
        }

        statusRow(overlayOk(), "Overlay (SYSTEM_ALERT_WINDOW)",
            if (overlayOk()) "Granted (DeX cursor, QR & Studio Lower Third overlays ready)" else "Grant permission to draw QR, Mouse cursor & Studio overlays on DeX",
            if (overlayOk()) null else s(R.string.allow)) { openOverlaySettings() }

        statusRow(storageOk(), s(R.string.st_storage), Store.folder.absolutePath, if (storageOk()) null else s(R.string.allow)) { askStorage() }
        statusRow(batteryOk(), s(R.string.st_battery), s(R.string.st_battery_detail), if (batteryOk()) null else s(R.string.allow)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
            }
        }
        val test = Ui.button(this, s(R.string.test_control), Ui.CARD2) {
            if (!Input.available) {
                Ui.toast(this, s(R.string.st_input_detail_off))
            } else {
                Ui.toast(this, s(R.string.test_control_hint))
                Ui.main.postDelayed({ Input.globalByName("notifications") }, 1500)
                Ui.main.postDelayed({ Input.globalByName("back") }, 4000)
            }
        }
        hostStatus.addView(Ui.full(test))
        updateDiag()
    }

    private fun updateDiag() {
        if (!::diag.isInitialized) return
        val err = Cfg.lastError.ifEmpty { InputService.lastError }
        diag.text = "Inputs received: ${Input.received}  ·  Backend: ${Input.lastInjectionBackend}  ·  Acc gestures: ${InputService.gestures}" +
            if (err.isNotEmpty()) "\nLast error: $err" else ""
    }

    private var lastHostSig = ""
    private var lastSetSig = ""
    private val liveTicker: Runnable = object : Runnable {
        override fun run() {
            updateHeaderStatus()
            updateTabBadges()
            if (tab == TAB_CHAT && Store.msgSeq != lastChatSeq) {
                renderChat()
            } else if (tab == TAB_INBOX && Db.seq != lastDbSeq) {
                renderInbox()
            } else if (tab == TAB_HOST) {
                val st = DisplayController.state
                val sig = "${ServerService.http?.running}|${Cfg.activePort}|${ServerService.wsClientsCount}|${Screen.running}|${Screen.mode}|${st.displayId}|${RootBridge.alive}|${InputService.inst != null}|${overlayOk()}|${storageOk()}|${batteryOk()}"
                if (sig != lastHostSig) {
                    lastHostSig = sig
                    renderHostStatus()
                } else updateDiag()
            } else if (tab == TAB_SETTINGS) {
                val st = DisplayController.state
                val sig = "${ServerService.http?.running}|${Cfg.activePort}|${ServerService.wsClientsCount}|${st.mode}|${st.displayId}|${Screen.running}|${Cfg.lastError}"
                if (sig != lastSetSig && ::settingsStatusTv.isInitialized) {
                    lastSetSig = sig
                    updateSettingsStatusBanner()
                }
            }
            Ui.main.postDelayed(this, 1000)
        }
    }

    private fun startScreen() {
        if (Cfg.serverEnabled) ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        if (!RootBridge.rootCaptureFailed && (RootBridge.alive || (Cfg.useRoot && RootBridge.hasSuBinary()) || AdbBridge.connected)) {
            if (RootBridge.alive && RootBridge.supportsSurfaceControl) {
                Screen.ensureStartedForActiveDisplay(this)
                if (auto) moveTaskToBack(true)
                return
            }
            Thread({
                val ok = RootBridge.startIfNeeded(false)
                Ui.main.post {
                    if (ok && RootBridge.supportsSurfaceControl && !RootBridge.rootCaptureFailed) {
                        Screen.ensureStartedForActiveDisplay(this)
                        if (auto) moveTaskToBack(true)
                    } else if (!auto) {
                        launchMediaProjectionPrompt()
                    }
                }
            }, "root-screen-start").apply { isDaemon = true; start() }
            return
        }
        launchMediaProjectionPrompt()
    }

    private fun launchMediaProjectionPrompt() {
        // Always launch system MediaProjection consent inside MainActivity's own window/display
        // (never onto DeX Display 1, which can freeze mouse/touch on Samsung Android 8/9 DeX).
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
        } catch (_: Exception) {
        }
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    private lateinit var settingsStatusTv: TextView

    private fun updateSettingsStatusBanner() {
        if (!::settingsStatusTv.isInitialized) return
        val running = ServerService.http?.running == true
        val st = DisplayController.state
        val statusWord = if (running) "RUNNING" else "STOPPED"
        val healLine = if (Cfg.healCount > 0 || Cfg.lastHealReason.isNotEmpty()) "\nSelfHeals: ${Cfg.healCount} (${Cfg.lastHealReason.ifEmpty { "ok" }})" else ""
        val errLine = Cfg.lastError.takeIf { it.isNotEmpty() }?.let { "\nError: $it" } ?: ""
        settingsStatusTv.text = "Status: $statusWord\n" +
            "IP: ${Util.ip()}   ·   Port: ${Cfg.activePort} (configured ${Cfg.port})\n" +
            "Connected WebSocket Clients: ${ServerService.wsClientsCount}\n" +
            "Current Mode: ${st.mode.uppercase()}   ·   ActiveDisplay: ${st.displayId} (${st.width}×${st.height})\n" +
            "Priv: ${RootBridge.privMode} (uid=${RootBridge.uid}, ADB=${AdbBridge.connected})   ·   Acc: ${InputService.inst != null}   ·   Capture: ${Screen.mode}" +
            healLine +
            errLine
    }

    private fun showSamsungOneUiTips() {
        val msg = """
Samsung S8+ / One UI Keep-Alive Checklist:
1. Tap 'Disable Battery Optimization' above so Android Doze allows Unrestricted background use.
2. Open Settings -> Device Care -> Battery -> App power management -> Never sleeping apps -> Add LocalDrop TV.
3. Turn OFF 'Put unused apps to sleep' and 'Adaptive battery' if running 24/7.
4. Open Recents view -> tap LocalDrop TV app icon -> choose 'Lock this app' so swiping Recents won't kill it.
5. Grant Root ('su' forever in Magisk) + 'Draw over other apps' + Accessibility Service so Display 1 DeX capture, cursor, and Lower Third never drop.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Keep Alive on Samsung One UI")
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showBlackBoxDialog() {
        val report = BlackBox.buildReportText(this)
        val tv = Ui.text(this, report, 11.5f, Ui.TEXT).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val p = Ui.dp(this@MainActivity, 10)
            setPadding(p, p, p, p)
        }
        val sv = ScrollView(this).apply {
            addView(tv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val box = Ui.vbox(this)
        box.addView(Ui.switchRow(this, "تتبع عميق للأوامر (Deep Trace)", "تسجيل كل حركة ماوس ورد النظام الفعلي على القرص", Cfg.deepTrace) {
            Cfg.deepTrace = it
            BlackBox.record("STATE", "BLACKBOX", "Deep trace toggled in App UI", "on" to it)
        })
        box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 340)))

        val row = Ui.hbox(this)
        row.setPadding(0, Ui.dp(this, 8), 0, 0)
        row.addView(Ui.weight(Ui.button(this, "💾 حفظ ملف", Ui.ACCENT) {
            bg.execute {
                val f = BlackBox.exportToDownloads(this)
                Ui.toast(this, if (f != null) "تم الحفظ في:\n${f.name}" else "فشل الحفظ")
            }
        }))
        row.addView(Ui.weight(Ui.button(this, "📤 مشاركة", Ui.CARD2) {
            bg.execute {
                val f = BlackBox.exportToDownloads(this)
                if (f != null) Ui.main.post { FileOps.shareExternal(this, f, "text/plain") }
                else Ui.toast(this, "فشل التصدير")
            }
        }))
        row.addView(Ui.weight(Ui.button(this, "📋 نسخ", Ui.CARD2) {
            FileOps.copyText(this, report)
        }))
        box.addView(row)

        AlertDialog.Builder(this)
            .setTitle("📦 الصندوق الأسود (Black Box)")
            .setView(box)
            .setPositiveButton("إغلاق", null)
            .setNeutralButton("مسح السجل") { _, _ ->
                BlackBox.clear()
                Ui.toast(this, "تم مسح سجل الصندوق الأسود")
            }
            .show()
    }

    private fun pinAppShortcut() {
        val launch = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val sm = getSystemService(android.content.pm.ShortcutManager::class.java)
                if (sm != null && sm.isRequestPinShortcutSupported) {
                    val info = android.content.pm.ShortcutInfo.Builder(this, "pin_localdrop_studio")
                        .setShortLabel("LocalDrop TV")
                        .setLongLabel("LocalDrop TV Studio")
                        .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_app))
                        .setIntent(launch)
                        .build()
                    val ok = sm.requestPinShortcut(info, null)
                    Ui.toast(this, if (ok) "اختر «إضافة» لتثبيت أيقونة LocalDrop TV" else "اضغط مطولاً على أيقونة التطبيق لإظهار الاختصارات")
                    return
                }
            } catch (_: Exception) {}
        }
        Ui.toast(this, "اضغط مطولاً على أيقونة LocalDrop TV لتثبيت الاختصار على الشاشة")
    }

    // ================================================================== settings
    private fun settingsTab() {
        // Live Server Status Card (Part 2)
        val c0 = Ui.card(this, 14)
        c0.addView(Ui.section(this, "Live Studio Server Status"))
        settingsStatusTv = Ui.text(this, "", 13f, Ui.TEXT)
        settingsStatusTv.setTextIsSelectable(true)
        c0.addView(settingsStatusTv)
        updateSettingsStatusBanner()

        val qrActionRow = Ui.hbox(this)
        qrActionRow.setPadding(0, Ui.dp(this, 8), 0, 0)
        qrActionRow.addView(Ui.weight(Ui.button(this, "Show QR (Phone + DeX)", Ui.ACCENT) {
            QrOverlayManager.showEverywhere(this)
        }))
        qrActionRow.addView(Ui.weight(Ui.button(this, "Restart Server", Ui.CARD2) {
            if (!Cfg.serverEnabled) Cfg.serverEnabled = true
            ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_RESTART))
            Ui.toast(this, "Restarting Studio Server...")
            Ui.main.postDelayed({ updateSettingsStatusBanner(); updateHeaderStatus() }, 700)
        }))
        c0.addView(qrActionRow)

        // Card 1: Server Control, Port, Identity
        val c1 = Ui.card(this, 14)
        c1.addView(Ui.section(this, "Server & Network Control"))
        c1.addView(Ui.switchRow(this, "Enable Studio Server", "Run HTTP + WebSocket server in foreground service", Cfg.serverEnabled) { en ->
            Cfg.serverEnabled = en
            if (en) {
                ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
                if (Cfg.watchdogEnabled) WatchdogReceiver.scheduleNext(this, 5000L)
            } else {
                WatchdogReceiver.cancel(this)
                Screen.stop()
                startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
            }
            Ui.main.postDelayed({ updateSettingsStatusBanner(); updateHeaderStatus() }, 500)
        })
        c1.addView(Ui.divider(this))

        c1.addView(Ui.text(this, "Server Port (1024 - 65535)", 13f, Ui.MUTED))
        val portRow = Ui.hbox(this)
        val portField = Ui.inputField(this, "8765", Cfg.port.toString(), false, true).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        portRow.addView(portField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = Ui.dp(this@MainActivity, 8)
        })
        portRow.addView(Ui.button(this, "Apply Port", Ui.ACCENT) {
            val raw = portField.text.toString().trim().toIntOrNull()
            if (raw == null || raw !in 1024..65535) {
                Ui.toast(this, "Invalid port: enter a number from 1024 to 65535")
                return@button
            }
            val changed = raw != Cfg.port || raw != Cfg.activePort
            Cfg.port = raw
            Cfg.activePort = raw
            if (changed && Cfg.serverEnabled) {
                ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_RESTART))
                Ui.toast(this, "Port updated to $raw — restarting server")
            } else {
                Ui.toast(this, "Port saved ($raw)")
            }
            Ui.main.postDelayed({ updateSettingsStatusBanner(); updateHeaderStatus() }, 700)
        })
        c1.addView(portRow)
        c1.addView(Ui.divider(this))

        c1.addView(Ui.text(this, s(R.string.device_name), 13f, Ui.MUTED))
        val name = Ui.inputField(this, s(R.string.device_name), Cfg.name, false, true)
        c1.addView(name)
        c1.addView(Ui.text(this, s(R.string.password), 13f, Ui.MUTED))
        val pass = Ui.inputField(this, s(R.string.password_hint), Cfg.password, false, true)
        c1.addView(pass)
        c1.addView(Ui.full(Ui.button(this, s(R.string.save), Ui.CARD2) {
            val renamed = name.text.toString().trim() != Cfg.name
            Cfg.name = name.text.toString()
            Cfg.password = pass.text.toString()
            Ui.toast(this, s(R.string.saved))
            updateHeaderStatus()
            if (renamed && ServerService.http?.running == true) {
                ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_RESTART))
            }
        }, 6))

        // Card 2: Startup, Watchdog, QR, Keep Screen On
        val c2 = Ui.card(this, 14)
        c2.addView(Ui.section(this, "Startup, QR & Watchdog"))
        c2.addView(Ui.switchRow(this, "Auto-Start Server on Boot", "Start automatically on device reboot", Cfg.autostart) { Cfg.autostart = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "Auto-Start on App Launch", "Start Studio Server immediately when opening app", Cfg.autoStartOnLaunch) { Cfg.autoStartOnLaunch = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "Auto-Start Screen Capture", "Request capture consent automatically if non-root", Cfg.autoScreen) { Cfg.autoScreen = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "Show QR Code on Launch", "Open compact QR dialog popup when starting app", Cfg.showQrOnLaunch) { Cfg.showQrOnLaunch = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "Keep Screen On", "Keep Phone/DeX display awake while Studio Server runs", Cfg.keepScreenOn) {
            Cfg.keepScreenOn = it
            syncKeepScreenOnFlag()
        })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "Auto-Restart / Watchdog (5s)", "Automatically revive HTTP server & capture if killed", Cfg.watchdogEnabled) {
            Cfg.watchdogEnabled = it
            if (it && Cfg.serverEnabled) WatchdogReceiver.scheduleNext(this, 5000L)
            else WatchdogReceiver.cancel(this)
        })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, "إصلاح ذاتي إجباري عند التهنج", "إعادة تشغيل قسري للتطبيق والسيرفر تلقائياً عند توقف الاستجابة", Cfg.autoForceRestart) {
            Cfg.autoForceRestart = it
        })
        c2.addView(Ui.full(Ui.button(this, "🔄 إعادة تشغيل إجبارية للتطبيق والسيرفر الآن", Ui.RED_DIM) {
            Ui.toast(this, "جارٍ إعادة التشغيل القسري وفتح السيرفر...")
            bg.execute { SelfHeal.forceRestartProcess(this, "inapp_manual_force_restart", reopenUi = true, manual = true) }
        }, 6))
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, s(R.string.set_notify), s(R.string.set_notify_sub), Cfg.notify) { Cfg.notify = it })

        // Card 3: Control Mode, Input Mode, Quality, Root
        val c3 = Ui.card(this, 14)
        c3.addView(Ui.section(this, "Control Mode, Input & Quality"))
        c3.addView(Ui.text(this, "Display Control Mode (applied immediately)", 13.5f, Ui.TEXT, true))
        val modeRg = RadioGroup(this)
        val modeOpts = listOf(
            Cfg.MODE_AUTO to "Auto (Display 1 DeX if valid, else Display 0 Phone)",
            Cfg.MODE_PHONE to "Force Phone (Display 0)",
            Cfg.MODE_DEX to "Force DeX (Display 1+)",
        )
        for ((i, pair) in modeOpts.withIndex()) {
            val rb = RadioButton(this)
            rb.id = 2000 + i
            rb.text = pair.second
            rb.setTextColor(Ui.TEXT)
            modeRg.addView(rb)
        }
        val modeIdx = modeOpts.indexOfFirst { it.first == Cfg.controlMode }.coerceAtLeast(0)
        modeRg.check(2000 + modeIdx)
        modeRg.setOnCheckedChangeListener { _, id ->
            val sel = modeOpts[(id - 2000).coerceIn(0, modeOpts.lastIndex)].first
            Cfg.controlMode = sel
            DisplayController.refresh(forceNotify = true)
            ServerService.broadcastStatus()
            updateSettingsStatusBanner()
            updateHeaderStatus()
        }
        c3.addView(modeRg)
        c3.addView(Ui.divider(this))

        c3.addView(Ui.text(this, "Default Input Mode", 13.5f, Ui.TEXT, true))
        val inpRg = RadioGroup(this)
        val inpOpts = listOf(
            Cfg.INPUT_MOUSE to "Mouse (Relative dx/dy + Cursor Hover + Click)",
            Cfg.INPUT_TOUCH to "Touch (Direct mapped X/Y Touch Injection)",
        )
        for ((i, pair) in inpOpts.withIndex()) {
            val rb = RadioButton(this)
            rb.id = 2100 + i
            rb.text = pair.second
            rb.setTextColor(Ui.TEXT)
            inpRg.addView(rb)
        }
        inpRg.check(if (Cfg.defaultInputMode == Cfg.INPUT_MOUSE) 2100 else 2101)
        inpRg.setOnCheckedChangeListener { _, id ->
            Cfg.defaultInputMode = if (id == 2100) Cfg.INPUT_MOUSE else Cfg.INPUT_TOUCH
            ServerService.broadcastStatus()
        }
        c3.addView(inpRg)
        c3.addView(Ui.divider(this))

        c3.addView(Ui.text(this, "Streaming Quality (Low / Medium / High — live)", 13.5f, Ui.TEXT, true))
        val rg = RadioGroup(this)
        val qn = listOf("Low (640p · 15fps · Fast)", "Medium (1280p · 25fps · Balanced)", "High (1920p · 30fps · Sharp)")
        for ((i, n) in qn.withIndex()) {
            val rb = RadioButton(this)
            rb.id = 1000 + i
            rb.text = n
            rb.setTextColor(Ui.TEXT)
            rg.addView(rb)
        }
        rg.check(1000 + Cfg.quality)
        rg.setOnCheckedChangeListener { _, id ->
            Cfg.quality = id - 1000
            Screen.applyQuality()
            ServerService.broadcastStatus()
        }
        c3.addView(rg)
        c3.addView(Ui.divider(this))

        c3.addView(Ui.switchRow(this, "Root Engine (InputManager + SurfaceControl)", "Use su daemon for true Display 1 DeX capture & injection", Cfg.useRoot) { en ->
            Cfg.useRoot = en
            if (en) {
                bg.execute {
                    RootBridge.startIfNeeded(forceRetry = true)
                    Screen.ensureStartedForActiveDisplay(this)
                    Ui.main.post { updateSettingsStatusBanner(); updateHeaderStatus() }
                }
            } else {
                RootBridge.stop()
            }
        })
        c3.addView(Ui.switchRow(this, s(R.string.set_vol_keys), s(R.string.set_vol_keys_sub), Cfg.remoteVolumeKeys) { Cfg.remoteVolumeKeys = it })
        c3.addView(Ui.switchRow(this, s(R.string.set_dex_pad), s(R.string.set_dex_pad_sub), Cfg.dexPadMode) { Cfg.dexPadMode = it })

        val sensLabel = Ui.text(this, "${s(R.string.set_sens)}: ${String.format(Locale.US, "%.1fx", Cfg.sens)}", 13.5f, Ui.TEXT, true)
        c3.addView(sensLabel)
        val sb = SeekBar(this)
        sb.max = 35
        sb.progress = ((Cfg.sens - 0.5f) * 10).toInt()
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    Cfg.sens = 0.5f + p / 10f
                    sensLabel.text = "${s(R.string.set_sens)}: ${String.format(Locale.US, "%.1fx", Cfg.sens)}"
                }
            }

            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {}
        })
        c3.addView(sb)
        c3.addView(Ui.divider(this))

        val phScaleLabel = Ui.text(this, "حجم النص على الهاتف (D0): ${String.format(Locale.US, "%.2fx", Cfg.phoneTextScale)}", 13.5f, Ui.TEXT, true)
        c3.addView(phScaleLabel)
        val phSb = SeekBar(this).apply {
            max = 20 // 0.80 .. 1.80
            progress = ((Cfg.phoneTextScale - 0.8f) * 20).toInt().coerceIn(0, 20)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val sc = 0.8f + p * 0.05f
                        Cfg.phoneTextScale = sc
                        phScaleLabel.text = "حجم النص على الهاتف (D0): ${String.format(Locale.US, "%.2fx", sc)}"
                    }
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {
                    StudioDb.setConfig("phone_text_scale", String.format(Locale.US, "%.2f", Cfg.phoneTextScale))
                    buildShell(); showTab(TAB_SETTINGS)
                }
            })
        }
        c3.addView(phSb)

        val dxScaleLabel = Ui.text(this, "حجم النص على شاشة DeX / التلفاز: ${String.format(Locale.US, "%.2fx", Cfg.dexTextScale)}", 13.5f, Ui.TEXT, true)
        c3.addView(dxScaleLabel)
        val dxSb = SeekBar(this).apply {
            max = 24 // 1.00 .. 2.20
            progress = ((Cfg.dexTextScale - 1.0f) * 20).toInt().coerceIn(0, 24)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val sc = 1.0f + p * 0.05f
                        Cfg.dexTextScale = sc
                        dxScaleLabel.text = "حجم النص على شاشة DeX / التلفاز: ${String.format(Locale.US, "%.2fx", sc)}"
                    }
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {
                    StudioDb.setConfig("dex_text_scale", String.format(Locale.US, "%.2f", Cfg.dexTextScale))
                    buildShell(); showTab(TAB_SETTINGS)
                }
            })
        }
        c3.addView(dxSb)

        // Card 4: Permissions, Battery Optimization, One UI Guide
        val c4 = Ui.card(this, 14)
        c4.addView(Ui.section(this, "System Permissions & One UI"))
        c4.addView(Ui.text(this, s(R.string.inbox_folder, Store.folder.absolutePath), 12.5f, Ui.MUTED))
        val sysRow = Ui.hbox(this)
        sysRow.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6))
        sysRow.addView(Ui.weight(Ui.button(this, "Accessibility", Ui.CARD2) {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
        }))
        sysRow.addView(Ui.weight(Ui.button(this, "Draw Over Apps", Ui.CARD2) {
            openOverlaySettings()
        }))
        c4.addView(sysRow)

        val sysRow2 = Ui.hbox(this)
        sysRow2.setPadding(0, 0, 0, Ui.dp(this, 6))
        sysRow2.addView(Ui.weight(Ui.button(this, "Ignore Battery Opt.", Ui.CARD2) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
            }
        }))
        sysRow2.addView(Ui.weight(Ui.button(this, "One UI Alive Guide", Ui.CARD2) {
            showSamsungOneUiTips()
        }))
        c4.addView(sysRow2)
        c4.addView(Ui.full(Ui.button(this, "📦 الصندوق الأسود (تشخيص وتصدير)", Ui.ACCENT) {
            showBlackBoxDialog()
        }, 4))
        c4.addView(Ui.full(Ui.button(this, "📌 تثبيت أيقونة اختصار على الرئيسية / DeX", Ui.CARD2) {
            pinAppShortcut()
        }, 4))
        c4.addView(Ui.divider(this))
        c4.addView(Ui.text(this, "LocalDrop TV Studio ${Cfg.VERSION}  ·  ${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", 12f, Ui.MUTED))

        // Kiosk Mode & Photo/Video Folders Card (SQLite StudioDb)
        val cKiosk = Ui.card(this, 14)
        cKiosk.addView(Ui.section(this, "📺 وضع الكشك ومجلدات الصور والفيديو (قاعدة البيانات)"))
        val kFoldersRow = Ui.hbox(this)
        kFoldersRow.addView(Ui.weight(Ui.button(this, "+ مجلد صور", Ui.ACCENT) { showAddFolderOptions("photo") }))
        kFoldersRow.addView(Ui.weight(Ui.button(this, "+ مجلد فيديو", Ui.ACCENT) { showAddFolderOptions("video") }))
        kFoldersRow.addView(Ui.weight(Ui.button(this, "↻ فحص", Ui.CARD2) {
            bg.execute {
                val n = StudioDb.rescanAllFolders()
                Ui.toast(this, "تم فحص $n ملف وإضافته لقائمة التشغيل")
                Ui.main.post { if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS) }
            }
        }))
        cKiosk.addView(kFoldersRow)

        val folders = StudioDb.listFolders()
        val itemsCount = StudioDb.listPlaylist(onlyEnabled = true).size
        cKiosk.addView(Ui.text(this, "المجلدات (${folders.size})  ·  عناصر التشغيل النشطة ($itemsCount)", 12.5f, Ui.MUTED))
        for (fd in folders) {
            val row = Ui.hbox(this)
            row.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4))
            val tag = if (fd.kind == "video") "🎬" else "🖼️"
            val tx = Ui.text(this, "$tag ${fd.label}\n${fd.path}", 12f, if (fd.enabled) Ui.TEXT else Ui.MUTED)
            row.addView(tx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Ui.button(this, if (fd.enabled) "تعطيل" else "تفعيل", Ui.CARD2) {
                StudioDb.toggleFolder(fd.id, !fd.enabled)
                showTab(TAB_SETTINGS)
            }.also { it.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0) })
            row.addView(Ui.button(this, "حذف", Ui.RED_DIM) {
                StudioDb.removeFolder(fd.id)
                showTab(TAB_SETTINGS)
            }.also { it.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0) })
            cKiosk.addView(row)
        }
        cKiosk.addView(Ui.divider(this))

        cKiosk.addView(Ui.text(this, "نوع تشغيل الكشك", 13.5f, Ui.TEXT, true))
        val kmRg = RadioGroup(this)
        val kmOpts = listOf(
            "mixed" to "مختلط (صور + فيديو)",
            "photo" to "صور فقط",
            "video" to "فيديو فقط",
            "board" to "لوحة الملاحظات والمواعيد فقط",
        )
        for ((i, pair) in kmOpts.withIndex()) {
            val rb = RadioButton(this).apply {
                id = 3100 + i
                text = pair.second
                setTextColor(Ui.TEXT)
            }
            kmRg.addView(rb)
        }
        val curKm = kmOpts.indexOfFirst { it.first == StudioDb.kioskMode() }.coerceAtLeast(0)
        kmRg.check(3100 + curKm)
        kmRg.setOnCheckedChangeListener { _, id ->
            StudioDb.setConfig("kiosk_mode", kmOpts[(id - 3100).coerceIn(0, 3)].first)
        }
        cKiosk.addView(kmRg)

        cKiosk.addView(Ui.text(this, "مدة عرض كل صورة (بالثواني)", 13f, Ui.MUTED))
        val secRow = Ui.hbox(this)
        val secInp = Ui.inputField(this, "6", StudioDb.slideSeconds().toString(), false, true).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        secRow.addView(secInp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = Ui.dp(this@MainActivity, 8) })
        secRow.addView(Ui.button(this, "حفظ", Ui.CARD2) {
            val sec = (secInp.text.toString().toIntOrNull() ?: 6).coerceIn(1, 3600)
            StudioDb.setConfig("slide_seconds", sec.toString())
            Ui.toast(this, "مدة العرض: $sec ثانية ✓")
        })
        cKiosk.addView(secRow)

        cKiosk.addView(Ui.switchRow(this, "تكرار القائمة تلقائياً (Loop)", "إعادة التشغيل عند انتهاء جميع الملفات", StudioDb.kioskLoop()) {
            StudioDb.setConfig("kiosk_loop", if (it) "1" else "0")
        })
        cKiosk.addView(Ui.switchRow(this, "ترتيب عشوائي (Shuffle)", "تبديل ترتيب الصور والفيديو في كل دورة", StudioDb.kioskShuffle()) {
            StudioDb.setConfig("kiosk_shuffle", if (it) "1" else "0")
        })
        cKiosk.addView(Ui.switchRow(this, "كتم صوت الفيديوهات", "تشغيل الفيديو صامتاً للخلفيات والعروض", StudioDb.kioskMute()) {
            StudioDb.setConfig("kiosk_mute", if (it) "1" else "0")
        })
        cKiosk.addView(Ui.switchRow(this, "تشغيل الكشك تلقائياً عند توصيل DeX", "يبدأ عرض الصور والفيديو مباشرة عند فتح شاشة التلفاز", StudioDb.kioskAutostartDex()) {
            StudioDb.setConfig("kiosk_autostart_dex", if (it) "1" else "0")
        })

        val kActRow = Ui.hbox(this)
        kActRow.setPadding(0, Ui.dp(this, 8), 0, 0)
        kActRow.addView(Ui.weight(Ui.button(this, "▶ تشغيل الكشك", Ui.ACCENT) {
            CommandRouter.onCommand(this, "kiosk_start", org.json.JSONObject())
        }))
        kActRow.addView(Ui.weight(Ui.button(this, "📋 لوحة المواعيد", Ui.CARD2) {
            CommandRouter.onCommand(this, "show_board", org.json.JSONObject())
        }))
        kActRow.addView(Ui.weight(Ui.button(this, "⏹ إيقاف", Ui.RED_DIM) {
            CommandRouter.onCommand(this, "kiosk_stop", org.json.JSONObject())
        }))
        cKiosk.addView(kActRow)
        cKiosk.addView(Ui.divider(this))

        cKiosk.addView(Ui.section(this, "📋 لوحة الملاحظات والمواعيد (تُعرض مباشرة على الشاشة)"))
        cKiosk.addView(Ui.switchRow(this, "إظهار لوحة الملاحظات والمواعيد على الكشك", "تظهر بجانب العرض أو كلوحة مواعيد على DeX والهاتف", StudioDb.boardEnabled()) {
            StudioDb.setConfig("board_enabled", if (it) "1" else "0")
            StudioStageActivity.refreshBoardIfOpen()
        })
        val nTitleInp = Ui.inputField(this, "عنوان الملاحظة / الموعد", "", false, true)
        val nTimeInp = Ui.inputField(this, "الوقت/التاريخ (مثال: 10:30 ص · الخميس)", "", false, true)
        val nBodyInp = Ui.inputField(this, "تفاصيل اختيارية...", "", false, true)
        val nKindRg = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("appointment" to "📅 موعد", "note" to "📝 ملاحظة", "urgent" to "🚨 عاجل").forEachIndexed { idx, p ->
            nKindRg.addView(RadioButton(this).apply { id = 4200 + idx; text = p.second; setTextColor(Ui.TEXT) })
        }
        nKindRg.check(4200)
        cKiosk.addView(nKindRg)
        cKiosk.addView(nTitleInp)
        cKiosk.addView(nTimeInp)
        cKiosk.addView(nBodyInp)
        cKiosk.addView(Ui.full(Ui.button(this, "➕ إضافة وعرض مباشرة على الكشك", Ui.ACCENT) {
            val k = when (nKindRg.checkedRadioButtonId) {
                4202 -> "urgent"
                4201 -> "note"
                else -> "appointment"
            }
            val added = StudioDb.addOrUpdateNote(-1L, nTitleInp.text.toString(), nBodyInp.text.toString(), nTimeInp.text.toString(), k, k == "urgent")
            if (added != null) {
                StudioStageActivity.refreshBoardIfOpen()
                Ui.toast(this, "تمت الإضافة للوحة ✓")
                showTab(TAB_SETTINGS)
            } else Ui.toast(this, "اكتب عنوان الملاحظة أو الموعد أولاً")
        }, 4))
        for (nt in StudioDb.listNotes()) {
            val nr = Ui.hbox(this)
            nr.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
            val tag = if (nt.kind == "urgent") "🚨" else if (nt.kind == "appointment") "📅" else "📝"
            val tm = if (nt.timeLabel.isNotEmpty()) " (${nt.timeLabel})" else ""
            nr.addView(Ui.text(this, "$tag ${nt.title}$tm", 12f, if (nt.enabled) Ui.TEXT else Ui.MUTED),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            nr.addView(Ui.button(this, if (nt.enabled) "✓" else "✕", Ui.CARD2) {
                StudioDb.toggleNote(nt.id, !nt.enabled)
                StudioStageActivity.refreshBoardIfOpen()
                showTab(TAB_SETTINGS)
            }.also { it.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0) })
            nr.addView(Ui.button(this, "🗑", Ui.RED_DIM) {
                StudioDb.deleteNote(nt.id)
                StudioStageActivity.refreshBoardIfOpen()
                showTab(TAB_SETTINGS)
            }.also { it.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0) })
            cKiosk.addView(nr)
        }

        content.addView(c0)
        content.addView(cKiosk)
        content.addView(Ui.grid2(this, listOf(c1, c2, c3, c4)))

        // Collapsed-by-default quiet Advanced Settings card: ADB over Network + Custom Commands
        val cAdv = Ui.card(this, 14)
        val advBody = Ui.vbox(this).apply { visibility = View.GONE }
        val advToggle = Ui.full(Ui.button(this, "🛠️ خيارات متقدمة: ADB عبر الشبكة وأوامر مخصصة ▾", Ui.CARD2) {})
        advToggle.setOnClickListener {
            val open = advBody.visibility != View.VISIBLE
            advBody.visibility = if (open) View.VISIBLE else View.GONE
            (advToggle as? Button)?.text = if (open) "🛠️ إخفاء الخيارات المتقدمة (ADB والأوامر المخصصة) ▴" else "🛠️ خيارات متقدمة: ADB عبر الشبكة وأوامر مخصصة ▾"
        }
        cAdv.addView(advToggle)

        val adbStatTv = Ui.text(this, "", 12f, Ui.MUTED).apply { setTextIsSelectable(true) }
        fun refreshAdbStat() {
            adbStatTv.text = "ADB TCP: ${if (AdbBridge.connected) "متصل ✓ (${AdbBridge.lastEndpoint})" else "غير متصل"} · " +
                "Companion: ${RootBridge.privMode} (uid=${RootBridge.uid})\n" +
                (if (AdbBridge.lastError.isNotEmpty()) "ملاحظة: ${AdbBridge.lastError}" else "لتشغيل ADB بدون روت: وصّل USB مرة واحدة ونفّذ adb tcpip ${Cfg.adbPort}")
        }
        refreshAdbStat()
        advBody.addView(adbStatTv)

        val adbRow = Ui.hbox(this)
        val adbHostInp = Ui.inputField(this, "127.0.0.1", Cfg.adbHost, false, true)
        val adbPortInp = Ui.inputField(this, "5555", Cfg.adbPort.toString(), false, true).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        adbRow.addView(adbHostInp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply { marginEnd = Ui.dp(this@MainActivity, 6) })
        adbRow.addView(adbPortInp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        advBody.addView(adbRow)

        advBody.addView(Ui.switchRow(this, "اتصال ADB تلقائي عند التشغيل", "يتصل بـ ADB TCP تلقائياً إذا كان المنفذ مفتوحاً", Cfg.adbAutoConnect) { Cfg.adbAutoConnect = it })

        val adbOutTv = Ui.text(this, "", 11.5f, Ui.TEXT).apply { setTextIsSelectable(true) }
        val adbBtns = Ui.hbox(this)
        adbBtns.addView(Ui.weight(Ui.button(this, "🔌 اتصال ADB", Ui.ACCENT) {
            Cfg.adbHost = adbHostInp.text.toString().trim().ifEmpty { "127.0.0.1" }
            Cfg.adbPort = (adbPortInp.text.toString().toIntOrNull() ?: 5555).coerceIn(1, 65535)
            adbOutTv.text = "جارٍ الاتصال بـ ${Cfg.adbHost}:${Cfg.adbPort}..."
            bg.execute {
                val (ok, msg) = AdbBridge.connect(Cfg.adbHost, Cfg.adbPort)
                if (ok) {
                    RootBridge.startViaAdbNow()
                    Screen.ensureStartedForActiveDisplay(this)
                }
                Ui.main.post {
                    refreshAdbStat()
                    updateSettingsStatusBanner()
                    adbOutTv.text = if (ok) "تم الاتصال ✓\n$msg\nCompanion: ${RootBridge.privMode}" else "فشل: $msg"
                }
            }
        }))
        adbBtns.addView(Ui.weight(Ui.button(this, "♿ تفعيل Accessibility", Ui.CARD2) {
            bg.execute {
                val res = AdbBridge.enableAccessibilityViaAdb()
                Ui.main.post { adbOutTv.text = if (res.ok) "تم تفعيل Accessibility بنجاح ✓" else "فشل: ${res.err}" }
            }
        }))
        advBody.addView(adbBtns)
        advBody.addView(Ui.divider(this))

        advBody.addView(Ui.section(this, "تشغيل أمر مخصص (ADB / Shell / Router)"))
        val cmdModeRg = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("adb" to "ADB", "shell" to "Shell محلي", "router" to "Router").forEachIndexed { idx, p ->
            cmdModeRg.addView(RadioButton(this).apply {
                id = 4100 + idx
                text = p.second
                setTextColor(Ui.TEXT)
            })
        }
        cmdModeRg.check(4100)
        advBody.addView(cmdModeRg)

        val customNameInp = Ui.inputField(this, "اسم الاختصار (عند الحفظ)", "", false, true)
        val customCmdInp = Ui.inputField(this, "مثال: dumpsys display | grep mDisplayId", "", false, true)
        advBody.addView(customNameInp)
        advBody.addView(customCmdInp)

        val cmdRunRow = Ui.hbox(this)
        fun selectedCmdMode(): String = when (cmdModeRg.checkedRadioButtonId) {
            4101 -> "shell"
            4102 -> "router"
            else -> "adb"
        }
        cmdRunRow.addView(Ui.weight(Ui.button(this, "▶ تنفيذ الآن", Ui.ACCENT) {
            val m = selectedCmdMode()
            val c = customCmdInp.text.toString().trim()
            if (c.isEmpty()) return@button
            adbOutTv.text = "⏳ تنفيذ ($m)..."
            bg.execute {
                val res = AdbBridge.executeAny(this, m, c)
                Ui.main.post {
                    refreshAdbStat()
                    adbOutTv.text = "[${res.mode} exit=${res.exitCode} ${res.elapsedMs}ms]\n${res.output.ifEmpty { res.err }}"
                }
            }
        }))
        cmdRunRow.addView(Ui.weight(Ui.button(this, "💾 حفظ كأمر", Ui.CARD2) {
            val nm = customNameInp.text.toString().trim().ifEmpty { customCmdInp.text.toString().trim().take(24) }
            val cmd = customCmdInp.text.toString().trim()
            if (AdbBridge.addOrUpdateCustomCommand("", nm, selectedCmdMode(), cmd) != null) {
                Ui.toast(this, "تم حفظ الأمر ✓")
                showTab(TAB_SETTINGS)
            }
        }))
        advBody.addView(cmdRunRow)

        val savedCmdBox = Ui.vbox(this)
        advBody.addView(savedCmdBox)
        for (cc in AdbBridge.listCustomCommands()) {
            val r = Ui.hbox(this)
            r.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
            r.addView(Ui.text(this, "${cc.name} [${cc.mode}]\n${cc.command}", 11.5f, Ui.TEXT),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(Ui.button(this, "▶", Ui.ACCENT) {
                adbOutTv.text = "⏳ ${cc.name}..."
                bg.execute {
                    val res = AdbBridge.executeAny(this, cc.mode, cc.command)
                    Ui.main.post {
                        refreshAdbStat()
                        adbOutTv.text = "[${cc.name} / ${res.mode} exit=${res.exitCode}]\n${res.output.ifEmpty { res.err }}"
                    }
                }
            }.also { it.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0) })
            r.addView(Ui.button(this, "✕", Ui.RED_DIM) {
                AdbBridge.deleteCustomCommand(cc.id)
                showTab(TAB_SETTINGS)
            }.also { it.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0) })
            savedCmdBox.addView(r)
        }
        advBody.addView(adbOutTv)
        cAdv.addView(advBody)
        content.addView(cAdv)
    }

    private fun showAddFolderOptions(kind: String) {
        val label = if (kind == "video") "الفيديو" else "الصور"
        val items = arrayOf(
            "تصفح المجلدات مباشرة (مستحسن)",
            "اختيار عبر مدير ملفات النظام (SAF)",
            "إدخال المسار يدوياً",
        )
        AlertDialog.Builder(this)
            .setTitle("إضافة مجلد $label")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> browseFolderPickerDialog(kind, "")
                    1 -> {
                        val code = if (kind == "video") REQ_VIDEO_DIR else REQ_PHOTO_DIR
                        try {
                            @Suppress("DEPRECATION")
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), code)
                        } catch (_: Exception) {
                            browseFolderPickerDialog(kind, "")
                        }
                    }
                    else -> {
                        val e = Ui.inputField(this, "/storage/emulated/0/${if (kind == "video") "Movies" else "Pictures"}", "", false, true)
                        AlertDialog.Builder(this)
                            .setTitle("مسار مجلد $label")
                            .setView(e)
                            .setPositiveButton("إضافة") { _, _ ->
                                val p = e.text.toString().trim()
                                if (p.isNotEmpty()) {
                                    bg.execute {
                                        StudioDb.addFolder(kind, p)
                                        Ui.main.post { if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS) }
                                    }
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun browseFolderPickerDialog(kind: String, path: String) {
        val snap = StudioDb.browseDirectories(path)
        val cur = snap.optString("current", "")
        val parent = snap.optString("parent", "")
        val dirs = snap.optJSONArray("dirs") ?: org.json.JSONArray()
        val entries = ArrayList<Pair<String, String>>()
        if (parent.isNotEmpty()) entries.add("⬆ .. (رجوع)" to parent)
        for (i in 0 until dirs.length()) {
            val d = dirs.getJSONObject(i)
            val ph = d.optInt("photos", 0)
            val vd = d.optInt("videos", 0)
            val badge = if (ph + vd > 0) "  (🖼️$ph 🎬$vd)" else ""
            entries.add("📁 ${d.optString("name")}$badge" to d.optString("path"))
        }
        AlertDialog.Builder(this)
            .setTitle("📁 $cur")
            .setItems(entries.map { it.first }.toTypedArray()) { _, w ->
                browseFolderPickerDialog(kind, entries[w].second)
            }
            .setPositiveButton("✅ اختيار هذا المجلد") { _, _ ->
                bg.execute {
                    StudioDb.addFolder(kind, cur)
                    Ui.toast(this, "تمت إضافة المجلد ✓")
                    Ui.main.post { if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ================================================================== results
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Store.reinit(this)
        }
        if (tab == TAB_HOST) renderHostStatus()
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_SAVE_AS) pendingSaveItem = null
            return
        }
        when (requestCode) {
            REQ_QR -> {
                if (data.getBooleanExtra(QrScanActivity.EXTRA_MANUAL, false)) {
                    manual()
                } else {
                    data.getStringExtra(QrScanActivity.EXTRA_RESULT)?.let { addByAddress(it, true) }
                }
            }
            REQ_PROJ -> {
                val did = DisplayController.state.displayId
                ServerService.start(
                    this,
                    Intent(this, ServerService::class.java)
                        .setAction(ServerService.ACT_PROJ)
                        .putExtra(ServerService.EXTRA_CODE, resultCode)
                        .putExtra(ServerService.EXTRA_DATA, data)
                        .putExtra(ServerService.EXTRA_DISPLAY, did),
                )
                if (auto) moveTaskToBack(true)
                Ui.main.postDelayed({
                    updateHeaderStatus()
                    if (tab == TAB_HOST) renderHostStatus()
                }, 800)
            }
            REQ_SEND -> {
                val h = sendTarget ?: return
                val uris = urisFrom(data)
                bg.execute { if (ensureAccess(h)) Transfer.sendFiles(this, h, uris) }
            }
            REQ_CHAT_FILE -> {
                handleChatAttachments(urisFrom(data))
            }
            REQ_SAVE_AS -> {
                val it = pendingSaveItem
                pendingSaveItem = null
                val uri = data.data
                if (it != null && uri != null) {
                    val src = File(it.path)
                    bg.execute {
                        val ok = src.isFile && FileOps.copyToSafUri(this, src, uri)
                        Ui.toast(this, s(if (ok) R.string.saved else R.string.move_failed))
                    }
                }
            }
            REQ_PHOTO_DIR, REQ_VIDEO_DIR -> {
                val uri = data.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                val kind = if (requestCode == REQ_VIDEO_DIR) "video" else "photo"
                bg.execute {
                    StudioDb.addFolder(kind, uri.toString())
                    Ui.toast(this, "تمت إضافة المجلد لقائمة الكشك ✓")
                    Ui.main.post { if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS) }
                }
            }
        }
    }
}
