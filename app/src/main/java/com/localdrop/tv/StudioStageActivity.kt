package com.localdrop.tv

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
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
 * TV Studio Stage Activity launched on DisplayController.state.displayId (Display 1 DeX or Display 0 Phone).
 * Handles:
 *  - open_gallery: full-screen photo / slideshow from Inbox or URL
 *  - play_video: full-screen VideoView player from Inbox or URL
 *  - media_control: play / pause / next / prev / stop
 *  - in-stage lower-third banner fallback when SYSTEM_ALERT_WINDOW is disabled
 */
class StudioStageActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "mode" // "gallery" | "video"
        const val EXTRA_SOURCE = "source"
        private var activeRef: WeakReference<StudioStageActivity>? = null

        fun launchGallery(ctx: Context, source: String) {
            launch(ctx, "gallery", source)
        }

        fun launchVideo(ctx: Context, source: String) {
            launch(ctx, "video", source)
        }

        private fun launch(ctx: Context, mode: String, source: String) {
            val did = DisplayController.state.displayId
            val i = Intent(ctx, StudioStageActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_SOURCE, source)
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
    private lateinit var lowerBox: LinearLayout
    private lateinit var lowerTitle: TextView
    private lateinit var lowerSub: TextView

    private var stageMode = "gallery"
    private var playlist = ArrayList<String>()
    private var idx = 0
    private var paused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        Store.init(this)
        activeRef = WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        videoView = VideoView(this).apply {
            visibility = View.GONE
        }
        statusTv = TextView(this).apply {
            setTextColor(Color.argb(190, 226, 232, 240))
            textSize = 13f
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            val p = Ui.dp(this@StudioStageActivity, 10)
            setPadding(p, p / 2, p, p / 2)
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
        root.addView(statusTv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        root.addView(lowerBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = Ui.dp(this@StudioStageActivity, 28)
            bottomMargin = Ui.dp(this@StudioStageActivity, 32)
        })
        setContentView(root)
        immersive()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIntent(intent)
    }

    override fun onDestroy() {
        if (activeRef?.get() === this) activeRef = null
        try { videoView.stopPlayback() } catch (_: Exception) {}
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun handleIntent(i: Intent) {
        stageMode = i.getStringExtra(EXTRA_MODE) ?: "gallery"
        val src = i.getStringExtra(EXTRA_SOURCE)?.trim() ?: ""
        buildPlaylist(stageMode, src)
        showCurrent()
        if (StudioOverlay.lowerThirdVisible && !StudioOverlay.canOverlay(this)) {
            setBanner(StudioOverlay.currentTitle, StudioOverlay.currentSubtitle, true)
        }
    }

    private fun buildPlaylist(mode: String, first: String) {
        playlist.clear()
        val exts = if (mode == "video") setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp")
        else setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

        if (first.isNotEmpty()) playlist.add(first)
        try {
            val files = Store.folder.listFiles()?.filter { it.isFile && it.extension.lowercase() in exts }
                ?.sortedByDescending { it.lastModified() } ?: emptyList()
            for (f in files) {
                if (playlist.none { it == f.name || it == f.absolutePath }) playlist.add(f.absolutePath)
            }
        } catch (_: Exception) {
        }
        idx = 0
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

    private fun showCurrent() {
        if (playlist.isEmpty()) {
            imageView.visibility = View.GONE
            videoView.visibility = View.GONE
            statusTv.text = "No ${if (stageMode == "video") "videos" else "photos"} available in LocalDrop folder"
            return
        }
        idx = ((idx % playlist.size) + playlist.size) % playlist.size
        val item = playlist[idx]
        val (file, uri) = resolveUriOrFile(item)
        statusTv.text = "${idx + 1}/${playlist.size}  ·  ${file?.name ?: item}"
        main.postDelayed({ statusTv.visibility = View.GONE }, 3500)
        statusTv.visibility = View.VISIBLE

        if (stageMode == "video") {
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            if (uri == null) {
                statusTv.text = "Video not found: $item"
                return
            }
            try {
                videoView.setVideoURI(uri)
                videoView.setOnPreparedListener { mp ->
                    mp.isLooping = false
                    if (!paused) videoView.start()
                }
                videoView.setOnErrorListener { _, what, extra ->
                    statusTv.visibility = View.VISIBLE
                    statusTv.text = "Video error ($what/$extra)"
                    true
                }
            } catch (e: Exception) {
                statusTv.visibility = View.VISIBLE
                statusTv.text = "Video error: ${e.message}"
            }
        } else {
            try { videoView.stopPlayback() } catch (_: Exception) {}
            videoView.visibility = View.GONE
            imageView.visibility = View.VISIBLE
            if (file != null) {
                val bmp = BitmapFactory.decodeFile(file.absolutePath)
                if (bmp != null) imageView.setImageBitmap(bmp)
                else statusTv.text = "Cannot decode image: ${file.name}"
            } else if (uri != null && (uri.scheme == "http" || uri.scheme == "https")) {
                thread(isDaemon = true) {
                    try {
                        val c = URL(uri.toString()).openConnection() as HttpURLConnection
                        c.connectTimeout = 5000
                        c.readTimeout = 8000
                        val bmp = BitmapFactory.decodeStream(c.inputStream)
                        c.disconnect()
                        runOnUiThread {
                            if (bmp != null) imageView.setImageBitmap(bmp)
                            else statusTv.text = "Failed to load URL image"
                        }
                    } catch (e: Exception) {
                        runOnUiThread { statusTv.text = "Image URL error: ${e.message}" }
                    }
                }
            } else {
                statusTv.text = "Photo not found: $item"
            }
        }
    }

    private fun applyMedia(cmd: String) {
        when (cmd) {
            "play" -> {
                paused = false
                if (stageMode == "video") try { videoView.start() } catch (_: Exception) {}
            }
            "pause" -> {
                paused = true
                if (stageMode == "video" && videoView.isPlaying) try { videoView.pause() } catch (_: Exception) {}
            }
            "playpause", "play_pause", "mediaplaypause" -> {
                if (stageMode == "video") {
                    if (videoView.isPlaying) {
                        paused = true
                        videoView.pause()
                    } else {
                        paused = false
                        videoView.start()
                    }
                }
            }
            "next" -> {
                idx++
                paused = false
                showCurrent()
            }
            "prev", "previous" -> {
                idx--
                paused = false
                showCurrent()
            }
            "stop" -> finish()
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
