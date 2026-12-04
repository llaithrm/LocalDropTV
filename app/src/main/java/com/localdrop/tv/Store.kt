package com.localdrop.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/** Devices, chat and file list kept in memory (a restart clears chat; files stay on disk). */
object Store {
    // Arabic text as escapes so the source stays ASCII.
    const val AR_DEVICE = "\u062C\u0647\u0627\u0632"                 // device
    const val AR_ALL = "\u0627\u0644\u0643\u0644"                    // everyone
    const val AR_LOCAL_FILE = "\u0645\u0644\u0641 \u0645\u062D\u0644\u064A" // local file
    const val AR_DELETED = "\u0645\u062D\u0630\u0648\u0641\u0629"    // deleted
    const val ICON_PHONE = "\uD83D\uDCF1"
    const val ICON_PC = "\uD83D\uDCBB"
    const val ICON_TV = "\uD83D\uDCFA"
    const val ICON_TABLET = "\uD83D\uDCDF"
    const val ICON_FOLDER = "\uD83D\uDCC1"
    const val HOST_CID = "host"

    private val COLORS = listOf("#0ea5e9", "#22c55e", "#f59e0b", "#ef4444", "#a855f7", "#14b8a6", "#ec4899", "#6366f1", "#84cc16", "#f97316")

    val epoch: Int = Random.nextInt(1, 1_000_000_000)

    lateinit var folder: File
        private set

    fun init(ctx: Context) {
        if (::folder.isInitialized) return
        var f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LocalDrop")
        try {
            f.mkdirs()
        } catch (_: Exception) {
        }
        if (!f.isDirectory || !f.canWrite()) {
            f = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "LocalDrop")
            f.mkdirs()
        }
        folder = f
    }

    /** Called again after the storage permission is granted. */
    fun reinit(ctx: Context) {
        val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LocalDrop")
        try {
            f.mkdirs()
        } catch (_: Exception) {
        }
        if (f.isDirectory && f.canWrite()) folder = f else if (!::folder.isInitialized) init(ctx)
    }

    // ------------------------------------------------------------------ devices
    class Dev(val cid: String) {
        var ip = ""
        var type = "unknown"
        var defName = AR_DEVICE
        var custom = ""
        var color = "#0ea5e9"
        var icon = ICON_PHONE
        var isHost = false
        var allowRemote = true
        var sessionGen = 1
        var lastSeen = 0L
        val name: String get() = custom.ifBlank { defName }

        fun json(now: Long): JSONObject = JSONObject()
            .put("cid", cid).put("ip", ip).put("device_type", type).put("name", name)
            .put("color", color).put("icon", icon).put("is_host", isHost).put("is_blocked", false)
            .put("allow_remote", allowRemote).put("session_gen", sessionGen)
            .put("online", isHost || now - lastSeen < 10_000)
    }

    private val devices = LinkedHashMap<String, Dev>()

    @Synchronized
    fun hostDev(): Dev {
        val d = devices.getOrPut(HOST_CID) { Dev(HOST_CID) }
        d.isHost = true
        d.type = "tv"
        d.icon = ICON_TV
        d.color = "#0ea5e9"
        d.defName = Cfg.name
        d.ip = Util.ip()
        d.lastSeen = System.currentTimeMillis()
        return d
    }

    @Synchronized
    fun touchDevice(cid: String, ip: String, dname: String, dtype: String): Dev {
        val d = devices.getOrPut(cid) {
            Dev(cid).also {
                it.color = COLORS[Math.floorMod(cid.hashCode(), COLORS.size)]
            }
        }
        d.ip = ip
        if (dname.isNotBlank()) d.defName = dname.take(36)
        if (dtype.isNotBlank()) d.type = dtype.take(20)
        d.icon = when {
            d.type.contains("desktop", true) || d.type.contains("pc", true) || d.type.contains("windows", true) -> ICON_PC
            d.type.contains("tablet", true) || d.type.contains("ipad", true) -> ICON_TABLET
            else -> if (d.icon == ICON_TV) ICON_PHONE else d.icon
        }
        d.lastSeen = System.currentTimeMillis()
        return d
    }

    @Synchronized
    fun rename(cid: String, name: String, color: String, icon: String): Boolean {
        val d = devices[cid] ?: return false
        if (cid == HOST_CID) Cfg.name = name else d.custom = name
        if (Regex("^#[0-9a-fA-F]{6}$").matches(color)) d.color = color
        if (icon.isNotEmpty()) d.icon = icon
        return true
    }

    @Synchronized
    fun setRemote(cid: String, allow: Boolean) {
        devices[cid]?.let { if (!it.isHost) it.allowRemote = allow }
    }

    @Synchronized
    fun kick(cid: String) {
        devices[cid]?.let { it.sessionGen++ }
    }

    @Synchronized
    fun dev(cid: String): Dev? = devices[cid]

    @Synchronized
    fun canRemote(cid: String, local: Boolean): Boolean = local || devices[cid]?.allowRemote ?: true

    @Synchronized
    fun devicesJson(): JSONArray {
        hostDev()
        val now = System.currentTimeMillis()
        val a = JSONArray()
        val list = devices.values.sortedWith(compareByDescending<Dev> { it.isHost }.thenByDescending { it.lastSeen })
        for (d in list) a.put(d.json(now))
        return a
    }

    // ------------------------------------------------------------------ chat
    class Msg(val id: Int, val ts: Long, val sender: String, val recipient: String, val text: String, val replyTo: Int?, val file: String) {
        var deleted = false
    }

    class ChatEntry(
        val id: Int,
        val ts: Long,
        val senderCid: String,
        val senderName: String,
        val senderColor: String,
        val senderIcon: String,
        val recipientName: String,
        val text: String,
        val replyBody: String?,
        val fileName: String,
        val isHost: Boolean,
    )

    private val msgs = ArrayList<Msg>()
    private var nextId = 1
    @Volatile var msgSeq = 0
        private set

    @Synchronized
    fun addMsg(sender: String, recipient: String, text: String, replyTo: Int?, file: String): JSONObject {
        val m = Msg(nextId++, System.currentTimeMillis(), sender, recipient.ifBlank { "all" }, text, replyTo, file)
        msgs.add(m)
        if (msgs.size > 2000) msgs.removeAt(0)
        msgSeq++
        return msgJson(m)
    }

    @Synchronized
    fun deleteMsg(id: Int, by: String, local: Boolean): Boolean {
        val m = msgs.firstOrNull { it.id == id } ?: return false
        if (!local && m.sender != by) return false
        m.deleted = true
        msgSeq++
        return true
    }

    @Synchronized
    fun chatSnapshot(): List<ChatEntry> {
        hostDev()
        val out = ArrayList<ChatEntry>(msgs.size)
        for (m in msgs) {
            if (m.deleted) continue
            val s = devices[m.sender]
            val r = if (m.recipient == "all") null else devices[m.recipient]
            val rep = m.replyTo?.let { rid -> msgs.firstOrNull { it.id == rid } }
            val repBody = rep?.let {
                val rName = devices[it.sender]?.name ?: AR_DEVICE
                val body = if (it.deleted) AR_DELETED else it.text.take(60)
                "$rName: $body"
            }
            val fn = if (m.file.isNotEmpty() && File(folder, m.file).isFile) m.file else ""
            out.add(ChatEntry(
                m.id,
                m.ts,
                m.sender,
                s?.name ?: if (m.sender == HOST_CID) Cfg.name else AR_DEVICE,
                s?.color ?: "#0ea5e9",
                s?.icon ?: if (m.sender == HOST_CID) ICON_TV else ICON_PHONE,
                r?.name ?: AR_ALL,
                m.text,
                repBody,
                fn,
                m.sender == HOST_CID,
            ))
        }
        return out
    }

    @Synchronized
    fun msgsJson(viewer: String, isHost: Boolean, after: Int): JSONArray {
        val a = JSONArray()
        for (m in msgs) {
            if (m.deleted || m.id <= after) continue
            if (!isHost && m.recipient != "all" && viewer != m.sender && viewer != m.recipient) continue
            a.put(msgJson(m))
        }
        return a
    }

    private val dateTimeFmt = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US)

    private fun formatMtime(ms: Long): String = synchronized(dateTimeFmt) {
        if (ms <= 0L) "" else dateTimeFmt.format(Date(ms))
    }

    /** Generates & caches a small JPEG thumbnail (max 180px) for image or video files. */
    fun thumbnailBytes(ctx: Context, f: File): ByteArray? {
        if (!f.isFile) return null
        val (cat, _) = classify(f.name)
        if (cat != "image" && cat != "video") return null
        val cacheDir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
        val key = Util.md5("${f.absolutePath}|${f.length()}|${f.lastModified()}").take(24)
        val cached = File(cacheDir, "$key.jpg")
        if (cached.isFile && cached.length() > 0L) {
            return try { cached.readBytes() } catch (_: Exception) { null }
        }
        val bmp: Bitmap = (try {
            if (cat == "image") {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, o)
                var sample = 1
                while (o.outWidth / sample > 220 || o.outHeight / sample > 220) sample *= 2
                BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            } else {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(f.absolutePath)
                    mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: mmr.getFrameAtTime(-1L)
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            null
        }) ?: return null

        return try {
            val maxDim = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
            val scaled = if (maxDim > 200) {
                val r = 200f / maxDim
                Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
            } else bmp
            val bos = ByteArrayOutputStream(8192)
            scaled.compress(Bitmap.CompressFormat.JPEG, 74, bos)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            val bytes = bos.toByteArray()
            try { cached.writeBytes(bytes) } catch (_: Exception) {}
            bytes
        } catch (_: Exception) {
            try { bmp.recycle() } catch (_: Exception) {}
            null
        }
    }

    /** Renders & caches a launcher icon PNG for an installed package so Browser Shortcuts show real app icons. */
    fun appIconBytes(ctx: Context, pkg: String): ByteArray? {
        if (pkg.isBlank() || pkg.contains('/') || pkg.contains('\\')) return null
        val cacheDir = File(ctx.cacheDir, "appicons").apply { mkdirs() }
        val safeName = Util.md5(pkg).take(20)
        val cached = File(cacheDir, "$safeName.png")
        if (cached.isFile && cached.length() > 0L) {
            return try { cached.readBytes() } catch (_: Exception) { null }
        }
        return try {
            val d = ctx.packageManager.getApplicationIcon(pkg)
            val sz = 72
            val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, sz, sz)
            d.draw(c)
            val bos = ByteArrayOutputStream(4096)
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bmp.recycle()
            val out = bos.toByteArray()
            try { cached.writeBytes(out) } catch (_: Exception) {}
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun msgJson(m: Msg): JSONObject {
        val s = devices[m.sender]
        val r = if (m.recipient == "all") null else devices[m.recipient]
        val o = JSONObject()
            .put("id", m.id).put("ts", m.ts).put("ts_str", formatMtime(m.ts)).put("sender_cid", m.sender)
            .put("sender_name", s?.name ?: AR_DEVICE).put("sender_color", s?.color ?: "#0ea5e9")
            .put("sender_icon", s?.icon ?: ICON_PHONE).put("recipient_cid", m.recipient)
            .put("recipient_name", r?.name ?: AR_ALL).put("text", m.text)
        val rep = m.replyTo?.let { rid -> msgs.firstOrNull { it.id == rid } }
        o.put("reply", if (rep == null) JSONObject.NULL else JSONObject()
            .put("id", rep.id).put("sender_name", devices[rep.sender]?.name ?: AR_DEVICE)
            .put("body", if (rep.deleted) AR_DELETED else rep.text.take(80)))
        val f = if (m.file.isEmpty()) null else File(folder, m.file)
        if (f != null && f.isFile) {
            val (cat, ext) = classify(f.name)
            val lm = f.lastModified()
            o.put("file", JSONObject().put("name", f.name).put("size", f.length()).put("category", cat)
                .put("is_image", cat == "image").put("has_thumb", cat == "image" || cat == "video")
                .put("mtime_ms", lm).put("mtime_str", formatMtime(lm)).put("ext", ext))
        } else {
            o.put("file", JSONObject.NULL)
        }
        return o
    }

    // ------------------------------------------------------------------ files
    class Meta(val uploader: String, val recipient: String)

    private val meta = HashMap<String, Meta>()
    private val downloads = HashMap<String, Int>()
    private val textExts = setOf("txt", "md", "json", "csv", "log", "xml", "html", "htm", "js", "css", "py", "kt", "java",
        "c", "cpp", "h", "ini", "cfg", "conf", "yaml", "yml", "nc", "gcode", "gc", "ngc", "tap", "svg", "bat", "sh")

    fun classify(name: String): Pair<String, String> {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = mime(name)
        val cat = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") -> "archive"
            ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "rtf") -> "document"
            ext == "apk" -> "app"
            ext in textExts -> "text"
            else -> "other"
        }
        return cat to (if (ext.isEmpty()) "FILE" else ext.uppercase())
    }

    fun mime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "txt", "log", "nc", "gcode", "gc", "ngc", "tap", "md", "csv" -> "text/plain"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            else -> "application/octet-stream"
        }
    }

    fun canTextPreview(f: File) = f.name.substringAfterLast('.', "").lowercase() in textExts && f.length() <= 512 * 1024

    /** null = name is unsafe. */
    fun safeFile(name: String): File? {
        val n = name.trim()
        if (n.isEmpty() || n.contains('/') || n.contains('\\') || n == "." || n == ".." || n.startsWith(".")) return null
        val f = File(folder, n)
        return if (f.canonicalFile.parentFile == folder.canonicalFile) f else null
    }

    fun cleanName(n0: String): String {
        var n = n0.replace('\\', '/').substringAfterLast('/').trim()
        n = n.replace(Regex("[\\x00-\\x1f<>:\"/\\\\|?*]"), "_").trim(' ', '.')
        if (n.isEmpty()) n = "file"
        if (n.length > 200) {
            val ext = n.substringAfterLast('.', "")
            n = if (ext.isNotEmpty() && ext.length < 12) n.take(199 - ext.length) + "." + ext else n.take(200)
        }
        return n
    }

    @Synchronized
    fun uniqueFile(name: String): File {
        var f = File(folder, name)
        if (!f.exists()) return f
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (true) {
            f = File(folder, "$stem ($i)$ext")
            if (!f.exists()) return f
            i++
        }
    }

    @Synchronized
    fun setMeta(name: String, uploader: String, recipient: String) {
        meta[name] = Meta(uploader, recipient)
    }

    @Synchronized
    fun countDownload(name: String) {
        downloads[name] = (downloads[name] ?: 0) + 1
    }

    @Synchronized
    fun canSee(name: String, viewer: String, isHost: Boolean): Boolean {
        if (isHost) return true
        val m = meta[name] ?: return true
        return m.recipient == "all" || viewer == m.recipient || viewer == m.uploader
    }

    @Synchronized
    fun uploaderOf(name: String): String = meta[name]?.uploader ?: ""

    @Synchronized
    fun filesJson(viewer: String, isHost: Boolean): JSONArray {
        val list = (folder.listFiles() ?: arrayOf()).filter { it.isFile && !it.name.startsWith(".") }
            .sortedByDescending { it.lastModified() }
        val a = JSONArray()
        for ((idx, f) in list.withIndex()) {
            val m = meta[f.name]
            val rec = m?.recipient ?: "all"
            val up = m?.uploader ?: ""
            if (!isHost && rec != "all" && viewer != rec && viewer != up) continue
            val (cat, ext) = classify(f.name)
            val ud = devices[up]
            val rd = if (rec == "all") null else devices[rec]
            val lm = f.lastModified()
            a.put(JSONObject()
                .put("id", idx + 1).put("name", f.name).put("size", f.length()).put("mime", mime(f.name))
                .put("category", cat).put("ext", ext).put("mtime", lm / 1000)
                .put("mtime_ms", lm).put("mtime_str", formatMtime(lm))
                .put("downloads", downloads[f.name] ?: 0).put("is_image", cat == "image")
                .put("has_thumb", cat == "image" || cat == "video")
                .put("can_text_preview", canTextPreview(f))
                .put("uploader_cid", up).put("uploader_name", ud?.name ?: AR_LOCAL_FILE)
                .put("uploader_color", ud?.color ?: "#64748b").put("uploader_icon", ud?.icon ?: ICON_FOLDER)
                .put("recipient_cid", rec).put("recipient_name", rd?.name ?: AR_ALL))
        }
        return a
    }

    // ------------------------------------------------------------------ clipboard history
    private val clips = ArrayList<JSONObject>()
    private var clipId = 1

    @Synchronized
    fun addClip(sender: String, text: String) {
        clips.add(0, JSONObject().put("id", clipId++).put("sender_cid", sender).put("text", text).put("created_at", System.currentTimeMillis()))
        while (clips.size > 40) clips.removeAt(clips.size - 1)
    }

    @Synchronized
    fun clipsJson(): JSONArray {
        val a = JSONArray()
        for (c in clips.take(20)) a.put(c)
        return a
    }

    fun publicSettings(): JSONObject = JSONObject()
        .put("server_title", Cfg.name)
        .put("show_qr_code", "1")
        .put("allow_client_delete", "1")
        .put("allow_client_rename", "1")
}
