package com.localdrop.tv

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * TV Studio Stage Activity launched on DisplayController.state.displayId (DeX Display 1+ or Phone Display 0).
 * Supports:
 *  - Database-driven Kiosk Mode (Photos + Videos + Live Notes & Appointments Board)
 *  - Non-blocking background image decode (never freezes UI/Main thread)
 *  - Per-display typography & adaptive layout (Phone portrait vs wide DeX TV screen)
 *  - Live SQLite StudioDb sync (slide duration, text scaling, notes/appointments, lower-third banner)
 */
class StudioStageActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "mode"     // "kiosk" | "gallery" | "video" | "board"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_ITEM_ID = "item_id"
        private var activeRef: WeakReference<StudioStageActivity>? = null

        fun launchKiosk(ctx: Context, startItemId: Long = -1L) {
            launch(ctx, "kiosk", "", startItemId)
        }

        fun launchBoard(ctx: Context) {
            launch(ctx, "board", "", -1L)
        }

        fun launchGallery(ctx: Context, source: String) {
            launch(ctx, "gallery", source, -1L)
        }

        fun launchVideo(ctx: Context, source: String) {
            launch(ctx, "video", source, -1L)
        }

        private fun launch(ctx: Context, mode: String, source: String, itemId: Long) {
            val did = DisplayController.state.displayId
            val i = Intent(ctx, StudioStageActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_SOURCE, source)
                .putExtra(EXTRA_ITEM_ID, itemId)
            try {
                if (did != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= 26) {
                    val opts = ActivityOptions.makeBasic().setLaunchDisplayId(did).toBundle()
                    ctx.startActivity(i, opts)
                } else {
                    ctx.startActivity(i)
                }
            } catch (_: Exception) {
                try { ctx.startActivity(i) } catch (_: Exception) {}
            }
        }

        fun handleMediaCommand(cmd: String): Boolean {
            val act = activeRef?.get() ?: return false
            act.runOnUiThread { act.applyMedia(cmd.lowercase()) }
            return true
        }

        fun jumpToItem(itemId: Long): Boolean {
            val act = activeRef?.get() ?: return false
            act.runOnUiThread { act.selectById(itemId) }
            return true
        }

        fun updateLowerThird(title: String, sub: String, show: Boolean): Boolean {
            val act = activeRef?.get() ?: return false
            act.runOnUiThread { act.setBanner(title, sub, show) }
            return true
        }

        fun refreshBoardIfOpen() {
            activeRef?.get()?.let { act ->
                act.runOnUiThread { act.renderBoard() }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val decodeExec = Executors.newSingleThreadExecutor()
    private val loadGen = AtomicInteger(0)
    private val clockFmt = SimpleDateFormat("HH:mm  ·  yyyy/MM/dd", Locale.US)

    private lateinit var splitLayout: LinearLayout
    private lateinit var mediaFrame: FrameLayout
    private lateinit var boardPane: LinearLayout
    private lateinit var boardHeaderTv: TextView
    private lateinit var boardClockTv: TextView
    private lateinit var boardScroll: ScrollView
    private lateinit var boardList: LinearLayout

    private lateinit var imageView: ImageView
    private lateinit var videoView: VideoView
    private lateinit var statusTv: TextView
    private lateinit var closeBtn: Button
    private lateinit var lowerBox: LinearLayout
    private lateinit var lowerTitle: TextView
    private lateinit var lowerSub: TextView

    private var stageMode = "kiosk"
    private var queue = ArrayList<StudioDb.MediaItem>()
    private var idx = 0
    private var paused = false
    private var lastDbSeq = -1
    private var currentBitmap: Bitmap? = null

    private val slideAdvance = Runnable {
        if (!isFinishing && !paused && queue.isNotEmpty()) {
            advanceNext()
        }
    }

    private val clockTick = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (::boardClockTv.isInitialized && boardPane.visibility == View.VISIBLE) {
                boardClockTv.text = clockFmt.format(Date())
            }
            main.postDelayed(this, 15_000L)
        }
    }

    private val dbWatcher = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val curSeq = StudioDb.seq
            if (curSeq != lastDbSeq) {
                lastDbSeq = curSeq
                if (StudioDb.getConfig("lower_third_visible", "0") == "1" && !StudioOverlay.canOverlay(this@StudioStageActivity)) {
                    setBanner(StudioDb.getConfig("lower_third_title", ""), StudioDb.getConfig("lower_third_subtitle", ""), true)
                } else if (StudioDb.getConfig("lower_third_visible", "0") == "0") {
                    setBanner("", "", false)
                }
                if (stageMode == "kiosk" || stageMode == "board") {
                    val ks = StudioDb.getConfig("kiosk_state", "playing")
                    if (ks == "stopped") {
                        finish()
                        return
                    }
                    paused = (ks == "paused")
                }
                renderBoard()
            }
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        Store.init(this)
        StudioDb.init(this)
        activeRef = WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        splitLayout = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        mediaFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        videoView = VideoView(this).apply { visibility = View.GONE }
        mediaFrame.addView(imageView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        mediaFrame.addView(videoView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        // Notes & Appointments Board Panel
        boardPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = Ui.dp(this@StudioStageActivity, if (Ui.isDexDisplay(this@StudioStageActivity)) 20 else 14)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(9, 17, 30))
            visibility = View.GONE
        }
        val bTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, Ui.dp(this@StudioStageActivity, 10))
        }
        boardHeaderTv = TextView(this).apply {
            setTextColor(Color.rgb(56, 189, 248))
            setTypeface(null, Typeface.BOLD)
        }
        boardClockTv = TextView(this).apply {
            setTextColor(Color.rgb(203, 213, 225))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        bTop.addView(boardHeaderTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bTop.addView(boardClockTv)
        boardPane.addView(bTop)

        val bDiv = View(this).apply { setBackgroundColor(Color.rgb(30, 58, 86)) }
        boardPane.addView(bDiv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1).coerceAtLeast(1)).apply {
            bottomMargin = Ui.dp(this@StudioStageActivity, 10)
        })

        boardScroll = ScrollView(this)
        boardList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        boardScroll.addView(boardList)
        boardPane.addView(boardScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        splitLayout.addView(mediaFrame)
        splitLayout.addView(boardPane)

        statusTv = TextView(this).apply {
            setTextColor(Color.argb(225, 226, 232, 240))
            textSize = Ui.scaledSp(this@StudioStageActivity, 12.5f)
            setBackgroundColor(Color.argb(165, 7, 15, 28))
            val p = Ui.dp(this@StudioStageActivity, 10)
            setPadding(p, p / 2, p, p / 2)
        }
        closeBtn = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = Ui.scaledSp(this@StudioStageActivity, 14f)
            background = GradientDrawable().apply {
                setColor(Color.argb(170, 30, 41, 59))
                cornerRadius = Ui.dp(this@StudioStageActivity, 18).toFloat()
            }
            setOnClickListener {
                StudioDb.setConfig("kiosk_state", "stopped")
                finish()
            }
        }

        lowerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            val px = Ui.dp(this@StudioStageActivity, 20)
            val py = Ui.dp(this@StudioStageActivity, 10)
            setPadding(px, py, px, py)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.argb(235, 14, 165, 233), Color.argb(235, 15, 23, 42))
            ).apply {
                cornerRadius = Ui.dp(this@StudioStageActivity, 12).toFloat()
            }
        }
        lowerTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = Ui.scaledSp(this@StudioStageActivity, 20f)
            setTypeface(null, Typeface.BOLD)
        }
        lowerSub = TextView(this).apply {
            setTextColor(Color.rgb(226, 232, 240))
            textSize = Ui.scaledSp(this@StudioStageActivity, 14f)
        }
        lowerBox.addView(lowerTitle)
        lowerBox.addView(lowerSub)

        root.addView(splitLayout, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(statusTv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = Ui.dp(this@StudioStageActivity, 12)
            topMargin = Ui.dp(this@StudioStageActivity, 12)
        })
        root.addView(closeBtn, FrameLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42), Gravity.TOP or Gravity.END).apply {
            rightMargin = Ui.dp(this@StudioStageActivity, 12)
            topMargin = Ui.dp(this@StudioStageActivity, 12)
        })
        root.addView(lowerBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = Ui.dp(this@StudioStageActivity, 28)
            bottomMargin = Ui.dp(this@StudioStageActivity, 32)
        })

        setContentView(root)
        immersive()
        handleIntent(intent)
        main.postDelayed(dbWatcher, 1000L)
        main.postDelayed(clockTick, 15_000L)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        renderBoard()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIntent(intent)
    }

    override fun onDestroy() {
        loadGen.incrementAndGet()
        main.removeCallbacks(slideAdvance)
        main.removeCallbacks(dbWatcher)
        main.removeCallbacks(clockTick)
        try { decodeExec.shutdownNow() } catch (_: Exception) {}
        if (activeRef?.get() === this) activeRef = null
        try { videoView.stopPlayback() } catch (_: Exception) {}
        currentBitmap?.recycle()
        currentBitmap = null
        if (stageMode == "kiosk" || stageMode == "board") StudioDb.setConfig("kiosk_state", "stopped")
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun handleIntent(i: Intent) {
        main.removeCallbacks(slideAdvance)
        stageMode = i.getStringExtra(EXTRA_MODE) ?: "kiosk"
        val src = i.getStringExtra(EXTRA_SOURCE)?.trim() ?: ""
        val targetItemId = i.getLongExtra(EXTRA_ITEM_ID, -1L)
        paused = false
        lastDbSeq = StudioDb.seq

        buildQueue(stageMode, src)
        if (targetItemId > 0) {
            val found = queue.indexOfFirst { it.id == targetItemId }
            if (found >= 0) idx = found
        }
        if (stageMode == "kiosk" || stageMode == "board") StudioDb.setConfig("kiosk_state", "playing")
        renderBoard()
        showCurrent()
        if (StudioOverlay.lowerThirdVisible && !StudioOverlay.canOverlay(this)) {
            setBanner(StudioOverlay.currentTitle, StudioOverlay.currentSubtitle, true)
        }
    }

    private fun renderBoard() {
        if (!::boardPane.isInitialized) return
        val notes = if (StudioDb.boardEnabled()) StudioDb.listNotes(onlyEnabled = true) else emptyList()
        val kMode = StudioDb.kioskMode()
        val layoutPref = StudioDb.boardLayout()
        val boardOnly = stageMode == "board" || (stageMode == "kiosk" && (kMode == "board" || (queue.isEmpty() && notes.isNotEmpty())))
        val showBoard = boardOnly || (notes.isNotEmpty() && StudioDb.boardEnabled())

        val dexWide = resources.configuration.screenWidthDp >= 640 &&
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        lowerTitle.textSize = Ui.scaledSp(this, 20f)
        lowerSub.textSize = Ui.scaledSp(this, 14f)
        statusTv.textSize = Ui.scaledSp(this, 12.5f)
        boardHeaderTv.textSize = Ui.scaledSp(this, 17f)
        boardClockTv.textSize = Ui.scaledSp(this, 13f)
        boardHeaderTv.text = "📋 " + StudioDb.boardTitle()
        boardClockTv.text = clockFmt.format(Date())

        if (!showBoard) {
            boardPane.visibility = View.GONE
            mediaFrame.visibility = View.VISIBLE
            splitLayout.orientation = LinearLayout.HORIZONTAL
            mediaFrame.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            return
        }

        if (boardOnly || layoutPref == "full") {
            mediaFrame.visibility = View.GONE
            boardPane.visibility = View.VISIBLE
            splitLayout.orientation = LinearLayout.VERTICAL
            boardPane.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        } else if (layoutPref == "banner" || !dexWide) {
            mediaFrame.visibility = View.VISIBLE
            boardPane.visibility = View.VISIBLE
            splitLayout.orientation = LinearLayout.VERTICAL
            mediaFrame.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, if (layoutPref == "banner") 2.6f else 1.5f)
            boardPane.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            mediaFrame.visibility = View.VISIBLE
            boardPane.visibility = View.VISIBLE
            splitLayout.orientation = LinearLayout.HORIZONTAL
            mediaFrame.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.2f)
            boardPane.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        boardList.removeAllViews()
        if (notes.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "لا توجد ملاحظات أو مواعيد مضافة حالياً.\nأضفها من صفحة التحكم ← الاستوديو ← لوحة الملاحظات والمواعيد."
                setTextColor(Color.rgb(148, 163, 184))
                textSize = Ui.scaledSp(this@StudioStageActivity, 14f)
                setPadding(0, Ui.dp(this@StudioStageActivity, 18), 0, 0)
            }
            boardList.addView(emptyTv)
            return
        }

        val cards = notes.map { n ->
            val bgColor = when (n.kind) {
                "urgent" -> Color.argb(220, 69, 10, 10)
                "appointment" -> Color.argb(220, 12, 42, 66)
                else -> Color.argb(220, 20, 32, 48)
            }
            val borderColor = when (n.kind) {
                "urgent" -> Color.rgb(239, 68, 68)
                "appointment" -> Color.rgb(14, 165, 233)
                else -> Color.rgb(51, 75, 102)
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val p = Ui.dp(this@StudioStageActivity, if (Ui.isDexDisplay(this@StudioStageActivity)) 16 else 12)
                setPadding(p, p, p, p)
                background = Ui.round(bgColor, Ui.dp(this@StudioStageActivity, 12).toFloat(), Ui.dp(this@StudioStageActivity, 2).coerceAtLeast(1), borderColor)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Ui.dp(this@StudioStageActivity, 10)
                }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val badge = when (n.kind) {
                "urgent" -> "🚨 عاجل"
                "appointment" -> "📅 موعد"
                else -> "📝 ملاحظة"
            } + if (n.pinned) "  📌" else ""
            val kindTv = TextView(this).apply {
                text = badge
                textSize = Ui.scaledSp(this@StudioStageActivity, 12f)
                setTextColor(borderColor)
                setTypeface(null, Typeface.BOLD)
            }
            top.addView(kindTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (n.timeLabel.isNotEmpty()) {
                val tmTv = TextView(this).apply {
                    text = "🕒 ${n.timeLabel}"
                    textSize = Ui.scaledSp(this@StudioStageActivity, 12.5f)
                    setTextColor(Color.WHITE)
                    setTypeface(null, Typeface.BOLD)
                    background = Ui.round(Color.argb(140, 14, 165, 233), Ui.dp(this@StudioStageActivity, 8).toFloat())
                    val ph = Ui.dp(this@StudioStageActivity, 8)
                    val pv = Ui.dp(this@StudioStageActivity, 3)
                    setPadding(ph, pv, ph, pv)
                }
                top.addView(tmTv)
            }
            card.addView(top)

            val titleTv = TextView(this).apply {
                text = n.title
                textSize = Ui.scaledSp(this@StudioStageActivity, 15.5f)
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, Ui.dp(this@StudioStageActivity, 4), 0, Ui.dp(this@StudioStageActivity, 2))
            }
            card.addView(titleTv)
            if (n.body.isNotEmpty()) {
                val bodyTv = TextView(this).apply {
                    text = n.body
                    textSize = Ui.scaledSp(this@StudioStageActivity, 13.5f)
                    setTextColor(Color.rgb(219, 230, 242))
                }
                card.addView(bodyTv)
            }
            card
        }

        if ((boardOnly || layoutPref == "full") && dexWide) {
            boardList.addView(Ui.grid2(this, cards))
        } else {
            for (c in cards) boardList.addView(c)
        }
    }

    private fun buildQueue(mode: String, first: String) {
        queue.clear()
        if (mode == "board") return
        if (mode == "kiosk") {
            if (StudioDb.kioskMode() == "board") return
            queue.addAll(StudioDb.kioskQueue())
        } else {
            val kind = if (mode == "video") "video" else "photo"
            if (first.isNotEmpty()) {
                queue.add(StudioDb.MediaItem(-100L, kind, first, first.substringAfterLast('/'), 0L, 0, true, 0L))
            }
            val dbItems = StudioDb.listPlaylist(kind, onlyEnabled = true)
            for (it in dbItems) {
                if (queue.none { q -> q.uri == it.uri || q.title == it.uri }) queue.add(it)
            }
            val exts = if (kind == "video") setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp")
            else setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
            try {
                val files = Store.folder.listFiles()?.filter { it.isFile && it.extension.lowercase() in exts }
                    ?.sortedByDescending { it.lastModified() } ?: emptyList()
                var fid = -200L
                for (f in files) {
                    if (queue.none { q -> q.uri == f.absolutePath || q.title == f.name }) {
                        queue.add(StudioDb.MediaItem(fid--, kind, f.absolutePath, f.name, 0L, queue.size, true, f.lastModified()))
                    }
                }
            } catch (_: Exception) {
            }
        }
        idx = 0
    }

    private fun selectById(itemId: Long) {
        if (queue.isEmpty()) buildQueue("kiosk", "")
        val pos = queue.indexOfFirst { it.id == itemId }
        if (pos >= 0) {
            idx = pos
            paused = false
            showCurrent()
        } else {
            StudioDb.listPlaylist().firstOrNull { it.id == itemId }?.let { item ->
                queue.add(0, item)
                idx = 0
                paused = false
                showCurrent()
            }
        }
    }

    private fun resolveUriOrFile(spec: String): Pair<File?, Uri?> {
        if (spec.startsWith("http://", true) || spec.startsWith("https://", true) || spec.startsWith("content://", true) || spec.startsWith("file://", true)) {
            return null to Uri.parse(spec)
        }
        val direct = File(spec)
        if (direct.isFile) return direct to Uri.fromFile(direct)
        val inBox = File(Store.folder, File(spec).name)
        if (inBox.isFile) return inBox to Uri.fromFile(inBox)
        return null to null
    }

    private fun decodeSampledBitmap(file: File?, uri: Uri?): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (file != null) {
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } else if (uri != null && uri.scheme == "content") {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }
            var sample = 1
            while (opts.outWidth / sample > 1920 || opts.outHeight / sample > 1920) sample *= 2
            val realOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            if (file != null) BitmapFactory.decodeFile(file.absolutePath, realOpts)
            else if (uri != null && uri.scheme == "content") contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, realOpts) }
            else null
        } catch (_: Exception) {
            null
        }
    }

    private fun showCurrent() {
        main.removeCallbacks(slideAdvance)
        val gen = loadGen.incrementAndGet()
        if (queue.isEmpty()) {
            imageView.visibility = View.GONE
            videoView.visibility = View.GONE
            val hasBoard = StudioDb.boardEnabled() && StudioDb.listNotes(onlyEnabled = true).isNotEmpty()
            if (stageMode == "board" || StudioDb.kioskMode() == "board" || hasBoard) {
                statusTv.visibility = View.GONE
            } else {
                statusTv.visibility = View.VISIBLE
                statusTv.text = "لا توجد ملفات أو ملاحظات — أضف مجلد صور/فيديو أو ملاحظات من الإعدادات أو المتصفح"
            }
            return
        }
        idx = ((idx % queue.size) + queue.size) % queue.size
        val item = queue[idx]
        StudioDb.setConfig("kiosk_now_playing_id", item.id.toString())
        StudioDb.setConfig("kiosk_now_playing_title", item.title)

        val (file, uri) = resolveUriOrFile(item.uri)
        statusTv.visibility = View.VISIBLE
        statusTv.text = "${idx + 1}/${queue.size} · ${item.title}"
        main.postDelayed({ if (!isFinishing) statusTv.visibility = View.GONE }, 3000)

        if (item.kind == "video") {
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            if (uri == null) {
                statusTv.visibility = View.VISIBLE
                statusTv.text = "ملف الفيديو غير موجود: ${item.title}"
                if (stageMode == "kiosk") main.postDelayed(slideAdvance, 2000L)
                return
            }
            try {
                videoView.setVideoURI(uri)
                videoView.setOnPreparedListener { mp ->
                    val mute = StudioDb.kioskMute()
                    mp.setVolume(if (mute) 0f else 1f, if (mute) 0f else 1f)
                    mp.isLooping = (queue.size == 1 && StudioDb.kioskLoop())
                    if (!paused) videoView.start()
                }
                videoView.setOnCompletionListener {
                    if (stageMode == "kiosk" && (StudioDb.kioskLoop() || idx + 1 < queue.size)) {
                        advanceNext()
                    }
                }
                videoView.setOnErrorListener { _, what, extra ->
                    statusTv.visibility = View.VISIBLE
                    statusTv.text = "خطأ فيديو ($what/$extra): ${item.title}"
                    if (stageMode == "kiosk") main.postDelayed(slideAdvance, 2500L)
                    true
                }
            } catch (e: Exception) {
                statusTv.visibility = View.VISIBLE
                statusTv.text = "Video error: ${e.message}"
                if (stageMode == "kiosk") main.postDelayed(slideAdvance, 2500L)
            }
        } else {
            try { videoView.stopPlayback() } catch (_: Exception) {}
            videoView.visibility = View.GONE
            imageView.visibility = View.VISIBLE
            decodeExec.execute {
                val bmp = if (uri != null && (uri.scheme == "http" || uri.scheme == "https")) {
                    try {
                        val c = URL(uri.toString()).openConnection() as HttpURLConnection
                        c.connectTimeout = 5000
                        c.readTimeout = 8000
                        BitmapFactory.decodeStream(c.inputStream).also { c.disconnect() }
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    decodeSampledBitmap(file, uri)
                }
                main.post {
                    if (!isFinishing && gen == loadGen.get()) {
                        applyPhotoBitmap(bmp, item.title)
                    } else {
                        bmp?.recycle()
                    }
                }
            }
            if ((stageMode == "kiosk" || StudioDb.getConfig("kiosk_enabled") == "1") && queue.size > 1 && !paused) {
                main.postDelayed(slideAdvance, StudioDb.slideSeconds() * 1000L)
            }
        }
    }

    private fun applyPhotoBitmap(bmp: Bitmap?, title: String) {
        if (bmp != null) {
            imageView.setImageBitmap(bmp)
            currentBitmap?.takeIf { it !== bmp }?.recycle()
            currentBitmap = bmp
        } else {
            statusTv.visibility = View.VISIBLE
            statusTv.text = "تعذّر فتح الصورة: $title"
        }
    }

    private fun advanceNext() {
        if (idx + 1 >= queue.size) {
            if (!StudioDb.kioskLoop()) {
                finish()
                return
            }
            if (stageMode == "kiosk") buildQueue("kiosk", "")
            else idx = 0
        } else {
            idx++
        }
        paused = false
        showCurrent()
    }

    private fun applyMedia(cmd: String) {
        when (cmd) {
            "play", "resume" -> {
                paused = false
                if (stageMode == "kiosk") StudioDb.setConfig("kiosk_state", "playing")
                if (queue.getOrNull(idx)?.kind == "video") try { videoView.start() } catch (_: Exception) {}
                else if (queue.size > 1) {
                    main.removeCallbacks(slideAdvance)
                    main.postDelayed(slideAdvance, StudioDb.slideSeconds() * 1000L)
                }
            }
            "pause" -> {
                paused = true
                main.removeCallbacks(slideAdvance)
                if (stageMode == "kiosk") StudioDb.setConfig("kiosk_state", "paused")
                if (queue.getOrNull(idx)?.kind == "video" && videoView.isPlaying) try { videoView.pause() } catch (_: Exception) {}
            }
            "playpause", "play_pause", "mediaplaypause" -> {
                applyMedia(if (paused || (queue.getOrNull(idx)?.kind == "video" && !videoView.isPlaying)) "play" else "pause")
            }
            "next" -> advanceNext()
            "prev", "previous" -> {
                idx--
                paused = false
                showCurrent()
            }
            "stop" -> {
                StudioDb.setConfig("kiosk_state", "stopped")
                finish()
            }
        }
    }

    private fun setBanner(t: String, s: String, show: Boolean) {
        if (!show || (t.isEmpty() && s.isEmpty())) {
            lowerBox.visibility = View.GONE
            return
        }
        lowerTitle.text = t
        lowerTitle.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
        lowerSub.text = s
        lowerSub.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        lowerBox.visibility = View.VISIBLE
    }
}
