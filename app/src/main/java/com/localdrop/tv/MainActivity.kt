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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
        Cfg.init(this)
        Store.init(this)
        Db.init(this)
        Input.init(this)
        ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        auto = intent?.getBooleanExtra(EXTRA_AUTO, false) == true
        tab = intent?.getIntExtra(EXTRA_TAB, TAB_DEVICES) ?: TAB_DEVICES
        lastConfigWidth = resources.configuration.screenWidthDp
        buildShell()
        showTab(tab)
        if ((auto || Cfg.autoScreen) && !Screen.running) startScreen()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            auto = true
            startScreen()
        }
        if (intent?.hasExtra(EXTRA_TAB) == true) showTab(intent.getIntExtra(EXTRA_TAB, TAB_DEVICES))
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
        updateHeaderStatus()
        if (tab == TAB_HOST || tab == TAB_INBOX || tab == TAB_CHAT) showTab(tab)
        Ui.main.removeCallbacks(liveTicker)
        Ui.main.postDelayed(liveTicker, 1000)
    }

    override fun onPause() {
        super.onPause()
        Ui.main.removeCallbacks(liveTicker)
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
        headSub.text = "${Cfg.name}  ·  http://${Util.ip()}:${Cfg.PORT}"
        headPills.removeAllViews()
        val dex = Util.isDexActive(this)
        fun addPill(label: String, bg: Int, fg: Int, stroke: Int) {
            val p = Ui.pill(this, label, bg, fg, stroke)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginStart = Ui.dp(this, 6)
            headPills.addView(p, lp)
        }
        addPill(
            s(if (dex) R.string.mode_badge_dex else R.string.mode_badge_phone),
            if (dex) Ui.ACCENT_DIM else Ui.CARD2,
            if (dex) Ui.ACCENT else Ui.MUTED,
            if (dex) Ui.ACCENT else Ui.BORDER,
        )
        addPill(
            if (Screen.running) "📺 ${Screen.realW}×${Screen.realH}" else "📺 متوقف",
            if (Screen.running) Ui.GREEN_DIM else Ui.CARD2,
            if (Screen.running) Ui.GREEN else Ui.MUTED,
            if (Screen.running) Ui.GREEN else Ui.BORDER,
        )
        addPill(
            if (Input.available) "👆 اللمس يعمل" else "⚠️ اللمس",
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
        row.addView(iconBox, LinearLayout.LayoutParams(sz, sz))
        if (item.category == "image" && item.path.isNotEmpty()) loadThumb(item.path, iv)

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
            val b = try {
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeFile(path, o)
                var sample = 1
                while (o.outWidth / sample > 160 || o.outHeight / sample > 160) sample *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = sample
                BitmapFactory.decodeFile(path, o2)
            } catch (_: Exception) {
                null
            }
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
        val url = "http://$ip:${Cfg.PORT}"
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
        val addr = Ui.text(this, "$url\nhttp://${Cfg.mdnsHost()}:${Cfg.PORT}", 14f, Ui.ACCENT, true)
        addr.gravity = Gravity.CENTER
        addr.setTextIsSelectable(true)
        qrCard.addView(addr)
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
        val all = Util.displays(this)
        val targetId = if (Screen.running) Screen.captureDisplayId else Util.resolveDisplayId(this, Util.currentDisplayId(this))
        val cur = all.firstOrNull { it.id == targetId } ?: all.firstOrNull()
        val listTxt = all.joinToString("  |  ") {
            val tag = if (it.isDefault) "هاتف" else "DeX/خارجية"
            "$tag (${it.width}×${it.height})"
        }
        val activeTxt = cur?.let { "${if (it.isDefault) "شاشة الهاتف" else it.name} (${it.width}×${it.height})" } ?: "غير محدد"
        return "الهدف: $activeTxt\nالمتصل: $listTxt" +
            if (all.any { !it.isDefault } && Build.VERSION.SDK_INT < 30) "\n" + s(R.string.st_display_dex_note) else ""
    }

    private fun pickDisplayDialog(restartCapture: Boolean) {
        val all = Util.displays(this)
        val opts = ArrayList<Pair<String, Int>>()
        opts.add(s(R.string.disp_auto) to -1)
        opts.add(s(R.string.disp_dex) to -2)
        opts.add(s(R.string.disp_phone) to 0)
        for (d in all) if (!d.isDefault) opts.add("${d.name} (${d.width}×${d.height})" to d.id)
        AlertDialog.Builder(this)
            .setTitle(R.string.set_target_disp)
            .setItems(opts.map { it.first }.toTypedArray()) { _, w ->
                Cfg.targetDisplay = opts[w].second
                updateHeaderStatus()
                if (tab == TAB_HOST) renderHostStatus()
                if (tab == TAB_SETTINGS) showTab(TAB_SETTINGS)
                if (restartCapture) startScreen()
            }
            .show()
    }

    private fun renderHostStatus() {
        if (!::hostStatus.isInitialized || tab != TAB_HOST) return
        hostStatus.removeAllViews()
        val server = ServerService.http?.running == true
        statusRow(server, s(R.string.st_server), if (server) "" else (ServerService.http?.error ?: ""),
            s(if (server) R.string.stop else R.string.start)) {
            if (server) {
                Screen.stop()
                startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
            } else ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
            Ui.main.postDelayed({ renderHostStatus() }, 600)
        }
        statusRow(Screen.running, s(R.string.st_screen), s(if (Screen.running) R.string.st_screen_detail_on else R.string.st_screen_detail_off),
            s(if (Screen.running) R.string.stop else R.string.start)) {
            if (Screen.running) Screen.stop() else startScreen()
            Ui.main.postDelayed({ renderHostStatus() }, 600)
        }
        statusRow(true, s(R.string.st_display), displaySummary(), s(R.string.st_display_choose)) {
            pickDisplayDialog(restartCapture = Screen.running)
        }
        val accSet = accEnabledInSettings()
        val accDetail = when {
            Input.available -> s(R.string.st_input_detail_on)
            accSet -> s(R.string.st_input_detail_stuck)
            else -> s(R.string.st_input_detail_off)
        }
        statusRow(Input.available, s(R.string.st_input), accDetail, s(R.string.open_settings)) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
            }
        }
        statusRow(storageOk(), s(R.string.st_storage), Store.folder.absolutePath, if (storageOk()) null else s(R.string.allow)) { askStorage() }
        statusRow(batteryOk(), s(R.string.st_battery), s(R.string.st_battery_detail), if (batteryOk()) null else s(R.string.allow)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                }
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
        val err = InputService.lastError
        diag.text = s(R.string.diag, Input.received, InputService.gestures) + if (err.isNotEmpty()) "\n" + s(R.string.diag_err, err) else ""
    }

    private var lastHostSig = ""
    private val liveTicker: Runnable = object : Runnable {
        override fun run() {
            updateHeaderStatus()
            updateTabBadges()
            if (tab == TAB_CHAT && Store.msgSeq != lastChatSeq) {
                renderChat()
            } else if (tab == TAB_INBOX && Db.seq != lastDbSeq) {
                renderInbox()
            } else if (tab == TAB_HOST) {
                val sig = "${ServerService.http?.running}|${Screen.running}|${Screen.captureDisplayId}|${Input.available}|${storageOk()}|${batteryOk()}|${Util.displays(this@MainActivity).size}"
                if (sig != lastHostSig) {
                    lastHostSig = sig
                    renderHostStatus()
                } else updateDiag()
            }
            Ui.main.postDelayed(this, 1000)
        }
    }

    private fun startScreen() {
        ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        if (Screen.running && Cfg.targetDisplay == -1) {
            if (auto) moveTaskToBack(true)
            return
        }
        val curDid = Util.currentDisplayId(this)
        val wantDid = Util.resolveDisplayId(this, curDid)
        if (wantDid != curDid && Build.VERSION.SDK_INT >= 26) {
            try {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(wantDid)
                startActivity(
                    Intent(this, ProjectionActivity::class.java)
                        .putExtra(ProjectionActivity.EXTRA_DISPLAY, wantDid)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    opts.toBundle(),
                )
                return
            } catch (_: Exception) {
            }
        }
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

    // ================================================================== settings
    private fun settingsTab() {
        val c1 = Ui.card(this, 14)
        c1.addView(Ui.section(this, s(R.string.sec_identity)))
        c1.addView(Ui.text(this, s(R.string.device_name), 13f, Ui.MUTED))
        val name = Ui.inputField(this, s(R.string.device_name), Cfg.name, false, true)
        c1.addView(name)
        c1.addView(Ui.text(this, s(R.string.password), 13f, Ui.MUTED))
        val pass = Ui.inputField(this, s(R.string.password_hint), Cfg.password, false, true)
        c1.addView(pass)
        c1.addView(Ui.full(Ui.button(this, s(R.string.save), Ui.ACCENT) {
            val renamed = name.text.toString().trim() != Cfg.name
            Cfg.name = name.text.toString()
            Cfg.password = pass.text.toString()
            Ui.toast(this, s(R.string.saved))
            updateHeaderStatus()
            if (renamed && ServerService.http?.running == true) {
                startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
                Ui.main.postDelayed({ ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START)) }, 800)
            }
        }, 6))

        val c2 = Ui.card(this, 14)
        c2.addView(Ui.section(this, s(R.string.sec_startup)))
        c2.addView(Ui.switchRow(this, s(R.string.autostart), s(R.string.autostart_sub), Cfg.autostart) { Cfg.autostart = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, s(R.string.set_auto_screen), s(R.string.set_auto_screen_sub), Cfg.autoScreen) { Cfg.autoScreen = it })
        c2.addView(Ui.divider(this))
        c2.addView(Ui.switchRow(this, s(R.string.set_notify), s(R.string.set_notify_sub), Cfg.notify) { Cfg.notify = it })

        val c3 = Ui.card(this, 14)
        c3.addView(Ui.section(this, s(R.string.sec_display_touch)))
        val dispLabel = when (Cfg.targetDisplay) {
            -2 -> s(R.string.disp_dex)
            0 -> s(R.string.disp_phone)
            -1 -> s(R.string.disp_auto)
            else -> "Display #${Cfg.targetDisplay}"
        }
        val dispRow = Ui.hbox(this)
        dispRow.addView(Ui.text(this, s(R.string.set_target_disp) + "\n$dispLabel", 13.5f, Ui.TEXT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dispRow.addView(Ui.button(this, s(R.string.st_display_choose), Ui.CARD2) { pickDisplayDialog(false) })
        c3.addView(dispRow)
        c3.addView(Ui.divider(this))
        c3.addView(Ui.switchRow(this, s(R.string.set_live), s(R.string.set_live_sub), Cfg.liveTouch) { Cfg.liveTouch = it })
        c3.addView(Ui.divider(this))
        c3.addView(Ui.switchRow(this, s(R.string.set_direct), s(R.string.set_direct_sub), Cfg.directTouch) { Cfg.directTouch = it })
        c3.addView(Ui.divider(this))
        c3.addView(Ui.switchRow(this, s(R.string.set_vol_keys), s(R.string.set_vol_keys_sub), Cfg.remoteVolumeKeys) { Cfg.remoteVolumeKeys = it })
        c3.addView(Ui.divider(this))
        c3.addView(Ui.switchRow(this, s(R.string.set_dex_pad), s(R.string.set_dex_pad_sub), Cfg.dexPadMode) { Cfg.dexPadMode = it })
        c3.addView(Ui.divider(this))
        c3.addView(Ui.text(this, s(R.string.ctl_quality), 13.5f, Ui.TEXT, true))
        val rg = RadioGroup(this)
        val qn = arrayOf(R.string.q_fast, R.string.q_balanced, R.string.q_sharp)
        for ((i, n) in qn.withIndex()) {
            val rb = RadioButton(this)
            rb.id = 1000 + i
            rb.text = s(n)
            rb.setTextColor(Ui.TEXT)
            rg.addView(rb)
        }
        rg.check(1000 + Cfg.quality)
        rg.setOnCheckedChangeListener { _, id -> Cfg.quality = id - 1000 }
        c3.addView(rg)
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

        val c4 = Ui.card(this, 14)
        c4.addView(Ui.section(this, s(R.string.sec_storage)))
        c4.addView(Ui.text(this, s(R.string.inbox_folder, Store.folder.absolutePath), 12.5f, Ui.MUTED))
        val sysRow = Ui.hbox(this)
        sysRow.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6))
        sysRow.addView(Ui.weight(Ui.button(this, s(R.string.st_input), Ui.CARD2) {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
        }))
        sysRow.addView(Ui.weight(Ui.button(this, s(R.string.st_battery), Ui.CARD2) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
            }
        }))
        c4.addView(sysRow)
        c4.addView(Ui.divider(this))
        c4.addView(Ui.text(this, "LocalDrop TV ${Cfg.VERSION}  ·  ${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", 12f, Ui.MUTED))

        content.addView(Ui.grid2(this, listOf(c1, c2, c3, c4)))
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
                val curDid = Util.currentDisplayId(this)
                val did = Util.resolveDisplayId(this, curDid)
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
        }
    }
}
