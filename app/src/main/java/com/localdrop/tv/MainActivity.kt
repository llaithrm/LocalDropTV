package com.localdrop.tv

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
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
import com.google.zxing.integration.android.IntentIntegrator
import com.journeyapps.barcodescanner.BarcodeEncoder
import java.io.File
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
        const val TAB_INBOX = 1
        const val TAB_HOST = 2
        const val TAB_SETTINGS = 3
        private const val REQ_PROJ = 11
        private const val REQ_STORAGE = 12
        private const val REQ_SEND = 13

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
    private val tabButtons = ArrayList<Button>()
    private var tab = TAB_DEVICES
    private var auto = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // allows file:// links when opening / sharing received files
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
        Cfg.init(this)
        Store.init(this)
        Db.init(this)
        Input.init(this)
        ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        auto = intent?.getBooleanExtra(EXTRA_AUTO, false) == true
        tab = intent?.getIntExtra(EXTRA_TAB, TAB_DEVICES) ?: TAB_DEVICES
        buildShell()
        showTab(tab)
        if (auto) startScreen()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            auto = true
            startScreen()
        }
        if (intent?.hasExtra(EXTRA_TAB) == true) showTab(intent.getIntExtra(EXTRA_TAB, TAB_DEVICES))
    }

    override fun onResume() {
        super.onResume()
        if (tab == TAB_HOST || tab == TAB_INBOX) showTab(tab)
        Ui.main.removeCallbacks(hostTicker)
        Ui.main.postDelayed(hostTicker, 1000)
    }

    override fun onPause() {
        super.onPause()
        Ui.main.removeCallbacks(hostTicker)
    }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)

    // ================================================================== shell
    private fun buildShell() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL

        val head = Ui.hbox(this)
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 6))
        head.addView(Ui.text(this, s(R.string.app_name), 22f, Ui.ACCENT, true))
        val sub = Ui.text(this, "  " + Cfg.name, 13f, Ui.MUTED)
        head.addView(sub)
        root.addView(head)

        scroll = ScrollView(this)
        content = Ui.vbox(this, 12)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val tabs = Ui.hbox(this)
        tabs.setBackgroundColor(Ui.CARD)
        val names = arrayOf(s(R.string.tab_devices), s(R.string.tab_inbox), s(R.string.tab_host), s(R.string.tab_settings))
        for ((i, n) in names.withIndex()) {
            val b = Button(this)
            b.text = n
            b.isAllCaps = false
            b.textSize = 13f
            b.setTextColor(Color.WHITE)
            b.setBackgroundColor(Color.TRANSPARENT)
            b.setOnClickListener { showTab(i) }
            tabs.addView(b, LinearLayout.LayoutParams(0, Ui.dp(this, 56), 1f))
            tabButtons.add(b)
        }
        root.addView(tabs)
        setContentView(root)
    }

    private fun showTab(t: Int) {
        tab = t
        for ((i, b) in tabButtons.withIndex()) {
            b.setTextColor(if (i == t) Ui.ACCENT else Ui.MUTED)
            b.background = if (i == t) Ui.round(Ui.CARD2, 0f) else null
        }
        val unseen = try { Db.unseen() } catch (_: Exception) { 0 }
        if (tabButtons.size > 1) tabButtons[1].text = s(R.string.tab_inbox) + if (unseen > 0 && t != TAB_INBOX) " ($unseen)" else ""
        content.removeAllViews()
        when (t) {
            TAB_DEVICES -> devicesTab()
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
        val row = Ui.hbox(this)
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_scan)) { scan() }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_qr), Ui.CARD2) { scanQr() }))
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_manual), Ui.CARD2) { manual() }))
        content.addView(row)
        scanStatus = Ui.text(this, "", 13f, Ui.MUTED)
        content.addView(scanStatus)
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
            devList.addView(Ui.text(this, s(R.string.dev_none), 14f, Ui.MUTED))
            return
        }
        for (h in list) devList.addView(deviceCard(h))
    }

    private fun deviceCard(h: Host): View {
        val c = Ui.card(this)
        val icon = if (h.platform == "android") "\uD83D\uDCF1" else "\uD83D\uDCBB"
        c.addView(Ui.text(this, "$icon  ${h.name}", 17f, if (h.online) Ui.TEXT else Ui.MUTED, true))
        val info = StringBuilder("${h.ip}:${h.port}")
        if (!h.online) info.append("  \u00B7  ").append(s(R.string.dev_offline))
        c.addView(Ui.text(this, info, 13f, Ui.MUTED))
        if (h.online) {
            val badges = StringBuilder()
            badges.append(if (h.screen) "\u2705 " + s(R.string.dev_screen_on) else "\u26AA " + s(R.string.dev_screen_off))
            badges.append("   ")
            badges.append(if (h.input) "\u2705 " + s(R.string.dev_input_on) else "\u26A0\uFE0F " + s(R.string.dev_input_off))
            if (h.auth) badges.append("   \uD83D\uDD12")
            c.addView(Ui.text(this, badges, 13f, Ui.TEXT))
        }
        val row = Ui.hbox(this)
        row.addView(Ui.weight(Ui.button(this, s(R.string.dev_control)) { openControl(h) }))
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
            val ii = IntentIntegrator(this)
            ii.setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            ii.setPrompt(s(R.string.dev_qr_prompt))
            ii.setBeepEnabled(false)
            ii.setOrientationLocked(false)
            ii.initiateScan()
        } catch (e: Exception) {
            Ui.toast(this, e.toString())
        }
    }

    private fun pickFilesFor(h: Host) {
        sendTarget = h
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = "*/*"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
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

    // ================================================================== inbox
    private var inboxCat = "all"
    private var inboxSearch = ""
    private lateinit var inboxList: LinearLayout
    private val thumbs = HashMap<String, Bitmap?>()
    private val timeFmt = SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.US)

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
        bg.execute { Db.markAllSeen() }
        val counts = try { Db.counts() } catch (_: Exception) { emptyMap() }
        val chips = Ui.hbox(this)
        for ((key, label) in cats) {
            val n = counts[key] ?: 0
            if (key != "all" && key != "out" && n == 0) continue
            val b = Ui.button(this, s(label) + "  $n", if (key == inboxCat) Ui.ACCENT else Ui.CARD2) {
                inboxCat = key
                showTab(TAB_INBOX)
            }
            b.textSize = 13f
            chips.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0)
            })
        }
        val hs = HorizontalScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        hs.addView(chips)
        content.addView(hs)

        val search = EditText(this)
        search.hint = s(R.string.inbox_search)
        search.setText(inboxSearch)
        search.setSingleLine()
        search.setTextColor(Ui.TEXT)
        search.setHintTextColor(Ui.MUTED)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                inboxSearch = e?.toString() ?: ""
                renderInbox()
            }
        })
        content.addView(Ui.full(search))
        content.addView(Ui.text(this, s(R.string.inbox_folder, Store.folder.absolutePath), 12f, Ui.MUTED))
        inboxList = Ui.vbox(this)
        content.addView(inboxList)
        renderInbox()
    }

    private fun renderInbox() {
        if (!::inboxList.isInitialized) return
        inboxList.removeAllViews()
        val items = try { Db.list(inboxCat, inboxSearch) } catch (_: Exception) { emptyList() }
        if (items.isEmpty()) {
            inboxList.addView(Ui.text(this, s(R.string.inbox_empty), 14f, Ui.MUTED))
            return
        }
        for (it in items) inboxList.addView(itemRow(it))
    }

    private fun itemRow(it: Db.Item): View {
        val row = Ui.hbox(this)
        row.background = Ui.round(Ui.CARD, Ui.dp(this, 12).toFloat())
        row.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 4))
        row.layoutParams = lp

        val iv = ImageView(this)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        val sz = Ui.dp(this, 52)
        val iconBox = FrameLayout(this)
        iconBox.background = Ui.round(Ui.CARD2, Ui.dp(this, 10).toFloat())
        val emoji = Ui.text(this, catIcon(it.category), 24f)
        emoji.gravity = Gravity.CENTER
        iconBox.addView(emoji, FrameLayout.LayoutParams(sz, sz))
        iconBox.addView(iv, FrameLayout.LayoutParams(sz, sz))
        row.addView(iconBox, LinearLayout.LayoutParams(sz, sz))
        if (it.category == "image" && it.path.isNotEmpty()) loadThumb(it.path, iv)

        val col = Ui.vbox(this)
        col.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 4), 0)
        val title = if (it.kind == "text") it.text.take(120) else it.name
        val t = Ui.text(this, title, 15f, Ui.TEXT, true)
        t.maxLines = 2
        col.addView(t)
        val meta = StringBuilder()
        meta.append(if (it.dir == "out") "\u2192 " else "\u2190 ").append(it.sender)
        if (it.kind == "file") meta.append("  \u00B7  ").append(Ui.size(it.size))
        meta.append("  \u00B7  ").append(timeFmt.format(Date(it.ts)))
        col.addView(Ui.text(this, meta, 12f, Ui.MUTED))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        row.setOnClickListener { _ -> openItem(it) }
        row.setOnLongClickListener { _ ->
            itemMenu(it)
            true
        }
        return row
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

    private fun openItem(it: Db.Item) {
        if (it.kind == "text") {
            AlertDialog.Builder(this).setTitle(it.sender).setMessage(it.text)
                .setPositiveButton(R.string.copy) { _, _ -> copy(it.text) }
                .setNegativeButton(android.R.string.cancel, null).show()
            return
        }
        val f = File(it.path)
        if (it.path.isEmpty() || !f.isFile) {
            Ui.toast(this, s(R.string.inbox_missing))
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(f), it.mime.ifEmpty { "*/*" })
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Ui.toast(this, s(R.string.inbox_no_app))
        }
    }

    private fun copy(t: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("LocalDrop", t))
        Ui.toast(this, s(R.string.copied))
    }

    private fun itemMenu(it: Db.Item) {
        val opts = ArrayList<Pair<String, () -> Unit>>()
        opts.add(s(R.string.open) to { openItem(it) })
        if (it.kind == "text") opts.add(s(R.string.copy) to { copy(it.text) })
        if (it.kind == "file" && it.path.isNotEmpty()) opts.add(s(R.string.share) to {
            try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(it.mime.ifEmpty { "*/*" })
                    .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(File(it.path))), s(R.string.share)))
            } catch (_: Exception) {
            }
        })
        opts.add(s(R.string.remove_from_list) to { Db.delete(it.id, false); renderInbox() })
        if (it.kind == "file" && it.path.isNotEmpty()) opts.add(s(R.string.delete_file) to {
            AlertDialog.Builder(this).setMessage(s(R.string.delete_confirm, it.name))
                .setPositiveButton(R.string.delete_file) { _, _ -> Db.delete(it.id, true); renderInbox() }
                .setNegativeButton(android.R.string.cancel, null).show()
        })
        AlertDialog.Builder(this).setTitle(if (it.kind == "text") it.text.take(40) else it.name)
            .setItems(opts.map { o -> o.first }.toTypedArray()) { _, w -> opts[w].second() }.show()
    }

    // ================================================================== this device (host)
    private lateinit var hostStatus: LinearLayout
    private lateinit var diag: TextView

    private fun hostTab() {
        val ip = Util.ip()
        val url = "http://$ip:${Cfg.PORT}"
        val qrCard = Ui.card(this)
        qrCard.gravity = Gravity.CENTER_HORIZONTAL
        qrCard.addView(Ui.text(this, Cfg.name, 20f, Ui.TEXT, true))
        val qr = ImageView(this)
        try {
            val size = Ui.dp(this, 220)
            qr.setImageBitmap(BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, size, size))
            qr.setBackgroundColor(Color.WHITE)
            val p = Ui.dp(this, 8)
            qr.setPadding(p, p, p, p)
        } catch (_: Exception) {
        }
        qrCard.addView(qr, LinearLayout.LayoutParams(Ui.dp(this, 236), Ui.dp(this, 236)).also { it.gravity = Gravity.CENTER_HORIZONTAL })
        qrCard.addView(Ui.text(this, s(R.string.host_qr_hint), 13f, Ui.MUTED).also { it.gravity = Gravity.CENTER })
        val addr = Ui.text(this, "$url\nhttp://${Cfg.mdnsHost()}:${Cfg.PORT}", 15f, Ui.ACCENT)
        addr.gravity = Gravity.CENTER
        addr.setTextIsSelectable(true)
        qrCard.addView(addr)
        if (Cfg.password.isNotEmpty()) qrCard.addView(Ui.text(this, "\uD83D\uDD12 " + s(R.string.host_has_password), 13f, Ui.AMBER).also { it.gravity = Gravity.CENTER })
        content.addView(qrCard)

        hostStatus = Ui.vbox(this)
        content.addView(hostStatus)
        diag = Ui.text(this, "", 12f, Ui.MUTED)
        content.addView(diag)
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
        val c = Ui.card(this)
        val top = Ui.hbox(this)
        top.addView(Ui.text(this, if (ok) "\u2705" else "\u274C", 18f))
        top.addView(Ui.text(this, "  $title", 16f, Ui.TEXT, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) top.addView(Ui.button(this, action, if (ok) Ui.CARD2 else Ui.ACCENT, onAction))
        c.addView(top)
        if (detail.isNotEmpty()) c.addView(Ui.text(this, detail, 13f, if (ok) Ui.MUTED else Ui.AMBER))
        hostStatus.addView(c)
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
    private val hostTicker: Runnable = object : Runnable {
        override fun run() {
            if (tab == TAB_HOST) {
                val sig = "${ServerService.http?.running}|${Screen.running}|${Input.available}|${storageOk()}|${batteryOk()}"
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
        if (Screen.running) {
            if (auto) moveTaskToBack(true)
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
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
        val c1 = Ui.card(this)
        c1.addView(Ui.text(this, s(R.string.device_name), 14f, Ui.MUTED))
        val name = EditText(this)
        name.setText(Cfg.name)
        name.setSingleLine()
        name.setTextColor(Ui.TEXT)
        c1.addView(name)
        c1.addView(Ui.text(this, s(R.string.password), 14f, Ui.MUTED))
        val pass = EditText(this)
        pass.setText(Cfg.password)
        pass.setSingleLine()
        pass.setTextColor(Ui.TEXT)
        pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        c1.addView(pass)
        c1.addView(Ui.full(Ui.button(this, s(R.string.save)) {
            val renamed = name.text.toString().trim() != Cfg.name
            Cfg.name = name.text.toString()
            Cfg.password = pass.text.toString()
            Ui.toast(this, s(R.string.saved))
            if (renamed && ServerService.http?.running == true) {
                // restart the server so the new name is announced on the network
                startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
                Ui.main.postDelayed({ ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START)) }, 800)
            }
        }))
        content.addView(c1)

        val c2 = Ui.card(this)
        fun check(label: Int, value: Boolean, set: (Boolean) -> Unit) {
            val cb = CheckBox(this)
            cb.text = s(label)
            cb.setTextColor(Ui.TEXT)
            cb.isChecked = value
            cb.setOnCheckedChangeListener { _, v -> set(v) }
            c2.addView(cb)
        }
        check(R.string.autostart, Cfg.autostart) { Cfg.autostart = it }
        check(R.string.set_notify, Cfg.notify) { Cfg.notify = it }
        check(R.string.set_live, Cfg.liveTouch) { Cfg.liveTouch = it }
        check(R.string.set_direct, Cfg.directTouch) { Cfg.directTouch = it }
        content.addView(c2)

        val c3 = Ui.card(this)
        c3.addView(Ui.text(this, s(R.string.ctl_quality), 14f, Ui.MUTED))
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
        c3.addView(Ui.text(this, s(R.string.set_sens), 14f, Ui.MUTED))
        val sb = SeekBar(this)
        sb.max = 35
        sb.progress = ((Cfg.sens - 0.5f) * 10).toInt()
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) Cfg.sens = 0.5f + p / 10f
            }

            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {}
        })
        c3.addView(sb)
        content.addView(c3)

        content.addView(Ui.text(this, "LocalDrop TV ${Cfg.VERSION}  \u00B7  ${Build.MODEL}  \u00B7  Android ${Build.VERSION.RELEASE}", 12f, Ui.MUTED))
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
        val qr = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (qr != null) {
            qr.contents?.let { addByAddress(it, true) }
            return
        }
        when (requestCode) {
            REQ_PROJ -> if (resultCode == RESULT_OK && data != null) {
                ServerService.start(this, Intent(this, ServerService::class.java)
                    .setAction(ServerService.ACT_PROJ)
                    .putExtra(ServerService.EXTRA_CODE, resultCode)
                    .putExtra(ServerService.EXTRA_DATA, data))
                if (auto) moveTaskToBack(true)
                Ui.main.postDelayed({ if (tab == TAB_HOST) renderHostStatus() }, 800)
            }
            REQ_SEND -> if (resultCode == RESULT_OK && data != null) {
                val h = sendTarget ?: return
                val uris = urisFrom(data)
                bg.execute { if (ensureAccess(h)) Transfer.sendFiles(this, h, uris) }
            }
        }
    }
}
