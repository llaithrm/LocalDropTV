package com.localdrop.tv

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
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
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * TV Studio Stage Activity launched on DisplayController.state.displayId (DeX Display 1 or Phone Display 0).
 * Supports:
 *  - Database-driven Kiosk Mode (loops configured Photo + Video folders with slide timer, shuffle, mute)
 *  - Single photo / gallery launch (open_gallery)
 *  - Single video launch (play_video)
 *  - Media commands (play / pause / playpause / next / prev / stop)
 *  - Live SQLite StudioDb sync (slide duration, lower-third banner, play specific item ID)
 */
class StudioStageActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "mode"     // "kiosk" | "gallery" | "video"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_ITEM_ID = "item_id"
        private var activeRef: WeakReference<StudioStageActivity>? = null

        fun launchKiosk(ctx: Context, startItemId: Long = -1L) {
            launch(ctx, "kiosk", "", startItemId)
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
    }

    private val main = Handler(Looper.getMainLooper())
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
                if (stageMode == "kiosk") {
                    val ks = StudioDb.getConfig("kiosk_state", "playing")
                    if (ks == "stopped") {
                        finish()
                        return
                    }
                    paused = (ks == "paused")
                }
            }
            main.postDelayed(this, 1200)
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

        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        videoView = VideoView(this).apply { visibility = View.GONE }

        statusTv = TextView(this).apply {
            setTextColor(Color.argb(215, 226, 232, 240))
            textSize = 12.5f
            setBackgroundColor(Color.argb(145, 7, 15, 28))
            val p = Ui.dp(this@StudioStageActivity, 10)
            setPadding(p, p / 2, p, p / 2)
        }
        closeBtn = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.argb(150, 30, 41, 59))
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
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        }
        lowerSub = TextView(this).apply {
            setTextColor(Color.rgb(226, 232, 240))
            textSize = 14f
        }
        lowerBox.addView(lowerTitle)
        lowerBox.addView(lowerSub)

        root.addView(imageView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(videoView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(statusTv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = Ui.dp(this@StudioStageActivity, 12)
            topMargin = Ui.dp(this@StudioStageActivity, 12)
        })
        root.addView(closeBtn, FrameLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38), Gravity.TOP or Gravity.END).apply {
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
        main.postDelayed(dbWatcher, 1200)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIntent(intent)
    }

    override fun onDestroy() {
        main.removeCallbacks(slideAdvance)
        main.removeCallbacks(dbWatcher)
        if (activeRef?.get() === this) activeRef = null
        try { videoView.stopPlayback() } catch (_: Exception) {}
        currentBitmap?.recycle()
        currentBitmap = null
        if (stageMode == "kiosk") StudioDb.setConfig("kiosk_state", "stopped")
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
        if (stageMode == "kiosk") StudioDb.setConfig("kiosk_state", "playing")
        showCurrent()
        if (StudioOverlay.lowerThirdVisible && !StudioOverlay.canOverlay(this)) {
            setBanner(StudioOverlay.currentTitle, StudioOverlay.currentSubtitle, true)
        }
    }

    private fun buildQueue(mode: String, first: String) {
        queue.clear()
        if (mode == "kiosk") {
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
            // Fallback scan Inbox if nothing added from DB yet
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
        if (queue.isEmpty()) {
            imageView.visibility = View.GONE
            videoView.visibility = View.GONE
            statusTv.visibility = View.VISIBLE
            statusTv.text = "لا توجد ملفات في قائمة التشغيل — أضف مجلد صور أو فيديو من الإعدادات أو المتصفح"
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
            if (uri != null && (uri.scheme == "http" || uri.scheme == "https")) {
                thread(isDaemon = true) {
                    try {
                        val c = URL(uri.toString()).openConnection() as HttpURLConnection
                        c.connectTimeout = 5000
                        c.readTimeout = 8000
                        val bmp = BitmapFactory.decodeStream(c.inputStream)
                        c.disconnect()
                        runOnUiThread { applyPhotoBitmap(bmp, item.title) }
                    } catch (e: Exception) {
                        runOnUiThread {
                            statusTv.visibility = View.VISIBLE
                            statusTv.text = "Image URL error: ${e.message}"
                        }
                    }
                }
            } else {
                val bmp = decodeSampledBitmap(file, uri)
                applyPhotoBitmap(bmp, item.title)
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
