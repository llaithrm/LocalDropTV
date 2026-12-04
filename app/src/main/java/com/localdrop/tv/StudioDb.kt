package com.localdrop.tv

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * SQLite database & command-queue engine for non-realtime Studio / Kiosk control:
 *  - media_folders: configured Photo and Video folders (filesystem paths or resolved SAF trees)
 *  - playlist_items: scanned/custom photos & videos synced across APK and Browser
 *  - studio_config: persistent Kiosk settings (mode, interval seconds, loop, shuffle, mute, autostart)
 *  - command_queue: reliable SQLite command queue for non-realtime Studio tasks
 */
object StudioDb {
    private val PHOTO_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp")

    class Folder(
        val id: Long,
        val kind: String, // "photo" | "video"
        val path: String,
        val label: String,
        val enabled: Boolean,
        val addedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("path", path)
            .put("label", label)
            .put("enabled", enabled)
            .put("added_at", addedAt)
    }

    class MediaItem(
        val id: Long,
        val kind: String, // "photo" | "video"
        val uri: String,
        val title: String,
        val folderId: Long,
        val sortOrder: Int,
        val enabled: Boolean,
        val addedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("uri", uri)
            .put("title", title)
            .put("folder_id", folderId)
            .put("sort_order", sortOrder)
            .put("enabled", enabled)
            .put("added_at", addedAt)
    }

    class NoteItem(
        val id: Long,
        val title: String,
        val body: String,
        val timeLabel: String,
        val kind: String, // "note" | "appointment" | "urgent"
        val pinned: Boolean,
        val enabled: Boolean,
        val sortOrder: Int,
        val updatedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("body", body)
            .put("time_label", timeLabel)
            .put("kind", kind)
            .put("pinned", pinned)
            .put("enabled", enabled)
            .put("sort_order", sortOrder)
            .put("updated_at", updatedAt)
    }

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "localdrop_studio.db", null, 2) {
        private fun ensureNotesTable(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS kiosk_notes(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "title TEXT NOT NULL, " +
                    "body TEXT NOT NULL DEFAULT '', " +
                    "time_label TEXT NOT NULL DEFAULT '', " +
                    "kind TEXT NOT NULL DEFAULT 'note', " +
                    "pinned INTEGER NOT NULL DEFAULT 0, " +
                    "enabled INTEGER NOT NULL DEFAULT 1, " +
                    "sort_order INTEGER NOT NULL DEFAULT 0, " +
                    "updated_at INTEGER NOT NULL)"
            )
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE media_folders(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "kind TEXT NOT NULL, " +
                    "path TEXT NOT NULL UNIQUE, " +
                    "label TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL DEFAULT 1, " +
                    "added_at INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE playlist_items(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "kind TEXT NOT NULL, " +
                    "uri TEXT NOT NULL UNIQUE, " +
                    "title TEXT NOT NULL, " +
                    "folder_id INTEGER NOT NULL DEFAULT 0, " +
                    "sort_order INTEGER NOT NULL DEFAULT 0, " +
                    "enabled INTEGER NOT NULL DEFAULT 1, " +
                    "added_at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE TABLE studio_config(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            db.execSQL(
                "CREATE TABLE command_queue(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "action TEXT NOT NULL, " +
                    "params TEXT NOT NULL, " +
                    "status TEXT NOT NULL DEFAULT 'pending', " +
                    "result TEXT NOT NULL DEFAULT '', " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            ensureNotesTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            ensureNotesTable(db)
        }
    }

    private var helper: Helper? = null
    private var appCtx: Context? = null
    private val queueLock = Object()
    private val queueExec = Executors.newSingleThreadExecutor()
    @Volatile private var workerStarted = false

    @Volatile var seq = 1
        private set

    @Synchronized
    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (helper == null) {
            helper = Helper(c)
            seedDefaults()
        }
        startWorkerIfNeeded()
    }

    private fun db(): SQLiteDatabase = helper!!.writableDatabase

    private fun seedDefaults() {
        val defaults = mapOf(
            "kiosk_enabled" to "0",
            "kiosk_mode" to "mixed",       // "mixed" | "photo" | "video" | "board"
            "slide_seconds" to "6",
            "kiosk_loop" to "1",
            "kiosk_shuffle" to "0",
            "kiosk_mute" to "0",
            "kiosk_autostart_dex" to "0",
            "kiosk_state" to "stopped",    // "stopped" | "playing" | "paused"
            "kiosk_now_playing_id" to "0",
            "kiosk_now_playing_title" to "",
            "lower_third_title" to "",
            "lower_third_subtitle" to "",
            "lower_third_visible" to "0",
            "board_enabled" to "1",
            "board_layout" to "side",      // "side" | "full" | "banner"
            "board_title" to "لوحة الملاحظات والمواعيد",
            "phone_text_scale" to Cfg.phoneTextScale.toString(),
            "dex_text_scale" to Cfg.dexTextScale.toString(),
            "app_control_mode" to Cfg.controlMode,
            "app_quality" to Cfg.qualityName(),
            "app_input_mode" to Cfg.defaultInputMode,
            "app_dex_pad" to if (Cfg.dexPadMode) "1" else "0",
            "app_keep_screen_on" to if (Cfg.keepScreenOn) "1" else "0",
            "app_auto_force_restart" to if (Cfg.autoForceRestart) "1" else "0",
        )
        val d = db()
        for ((k, v) in defaults) {
            val cv = ContentValues().apply { put("k", k); put("v", v) }
            d.insertWithOnConflict("studio_config", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun startWorkerIfNeeded() {
        if (workerStarted) return
        workerStarted = true
        queueExec.execute {
            while (true) {
                try {
                    val didWork = processNextPending()
                    if (!didWork) {
                        synchronized(queueLock) {
                            queueLock.wait(2500)
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun bumpSeq() {
        seq++
    }

    // ------------------------------------------------------------------ Config
    @Synchronized
    fun getConfig(key: String, def: String = ""): String {
        db().rawQuery("SELECT v FROM studio_config WHERE k=?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else def
        }
    }

    private val allowedConfigKeys = setOf(
        "kiosk_enabled", "kiosk_mode", "slide_seconds", "kiosk_loop", "kiosk_shuffle",
        "kiosk_mute", "kiosk_autostart_dex", "kiosk_state", "kiosk_now_playing_id",
        "kiosk_now_playing_title", "lower_third_title", "lower_third_subtitle", "lower_third_visible",
        "board_enabled", "board_layout", "board_title",
        "phone_text_scale", "dex_text_scale",
        "app_control_mode", "app_quality", "app_input_mode", "app_dex_pad",
        "app_keep_screen_on", "app_auto_force_restart",
    )

    private fun applyConfigKeysToRuntime(changed: Map<String, String>) {
        if (changed.isEmpty()) return
        var displayChanged = false
        var qualityChanged = false
        var statusChanged = false
        for ((k, v) in changed) {
            when (k) {
                "phone_text_scale" -> v.toFloatOrNull()?.let { Cfg.phoneTextScale = it; statusChanged = true }
                "dex_text_scale" -> v.toFloatOrNull()?.let { Cfg.dexTextScale = it; statusChanged = true }
                "app_control_mode" -> {
                    val m = v.lowercase()
                    if (m != Cfg.controlMode) {
                        Cfg.controlMode = m
                        displayChanged = true
                    }
                }
                "app_quality" -> {
                    if (v.lowercase() != Cfg.qualityName()) {
                        Cfg.setQualityByName(v)
                        qualityChanged = true
                    }
                }
                "app_input_mode" -> {
                    Cfg.defaultInputMode = v
                    statusChanged = true
                }
                "app_dex_pad" -> {
                    Cfg.dexPadMode = (v == "1" || v.equals("true", true))
                    statusChanged = true
                }
                "app_keep_screen_on" -> {
                    Cfg.keepScreenOn = (v == "1" || v.equals("true", true))
                    Ui.main.post { MainActivity.activeInstance()?.syncKeepScreenOnFromDb() }
                }
                "app_auto_force_restart" -> {
                    Cfg.autoForceRestart = (v == "1" || v.equals("true", true))
                    statusChanged = true
                }
                "lower_third_visible", "lower_third_title", "lower_third_subtitle" -> {
                    // Propagate live lower-third changes written directly to DB
                }
            }
        }
        if ("lower_third_visible" in changed || "lower_third_title" in changed || "lower_third_subtitle" in changed) {
            val vis = getConfig("lower_third_visible", "0") == "1"
            if (vis) StudioOverlay.showLowerThird(getConfig("lower_third_title", ""), getConfig("lower_third_subtitle", ""))
            else StudioOverlay.hideLowerThird()
        }
        if (displayChanged) DisplayController.refresh(forceNotify = true)
        if (qualityChanged) Screen.applyQuality()
        if (statusChanged || displayChanged || qualityChanged) {
            BlackBox.record("I", "DB_CFG", "Applied SQLite config changes", "keys" to changed.keys.joinToString(","))
            ServerService.broadcastStatus()
        }
    }

    @Synchronized
    fun setConfig(key: String, value: String) {
        val cv = ContentValues().apply { put("k", key); put("v", value) }
        db().insertWithOnConflict("studio_config", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        bumpSeq()
        applyConfigKeysToRuntime(mapOf(key to value))
    }

    @Synchronized
    fun setConfigBulk(obj: JSONObject) {
        val applied = LinkedHashMap<String, String>()
        val it = obj.keys()
        val d = db()
        d.beginTransaction()
        try {
            while (it.hasNext()) {
                val k = it.next()
                if (k !in allowedConfigKeys) continue
                val v = obj.optString(k, "")
                val cv = ContentValues().apply { put("k", k); put("v", v) }
                d.insertWithOnConflict("studio_config", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                applied[k] = v
            }
            d.setTransactionSuccessful()
            bumpSeq()
        } finally {
            d.endTransaction()
        }
        applyConfigKeysToRuntime(applied)
    }

    @Synchronized
    fun configJson(): JSONObject {
        val out = JSONObject()
        db().rawQuery("SELECT k, v FROM studio_config", null).use { c ->
            while (c.moveToNext()) out.put(c.getString(0), c.getString(1))
        }
        return out
    }

    fun slideSeconds(): Int = (getConfig("slide_seconds", "6").toIntOrNull() ?: 6).coerceIn(1, 3600)
    fun kioskMode(): String = getConfig("kiosk_mode", "mixed").let {
        if (it == "photo" || it == "video" || it == "board") it else "mixed"
    }
    fun kioskLoop(): Boolean = getConfig("kiosk_loop", "1") != "0"
    fun kioskShuffle(): Boolean = getConfig("kiosk_shuffle", "0") == "1"
    fun kioskMute(): Boolean = getConfig("kiosk_mute", "0") == "1"
    fun kioskAutostartDex(): Boolean = getConfig("kiosk_autostart_dex", "0") == "1"
    fun boardEnabled(): Boolean = getConfig("board_enabled", "1") != "0"
    fun boardLayout(): String = getConfig("board_layout", "side").let {
        if (it == "full" || it == "banner") it else "side"
    }
    fun boardTitle(): String = getConfig("board_title", "لوحة الملاحظات والمواعيد").ifBlank { "لوحة الملاحظات والمواعيد" }

    // ------------------------------------------------------------------ Notes & Appointments Board
    @Synchronized
    fun addOrUpdateNote(
        id: Long = -1L,
        title: String,
        body: String = "",
        timeLabel: String = "",
        kind: String = "note",
        pinned: Boolean = false,
    ): NoteItem? {
        val cleanTitle = title.trim().take(140)
        if (cleanTitle.isEmpty()) return null
        val cleanKind = when (kind.lowercase()) {
            "appointment", "schedule", "موعد" -> "appointment"
            "urgent", "alert", "عاجل" -> "urgent"
            else -> "note"
        }
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", cleanTitle)
            put("body", body.trim().take(1000))
            put("time_label", timeLabel.trim().take(80))
            put("kind", cleanKind)
            put("pinned", if (pinned) 1 else 0)
            put("updated_at", now)
        }
        val targetId = if (id > 0L) {
            db().update("kiosk_notes", cv, "id=?", arrayOf(id.toString()))
            id
        } else {
            cv.put("enabled", 1)
            cv.put("sort_order", (listNotes().maxOfOrNull { it.sortOrder } ?: 0) + 1)
            db().insert("kiosk_notes", null, cv)
        }
        bumpSeq()
        return listNotes().firstOrNull { it.id == targetId }
    }

    @Synchronized
    fun toggleNote(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0); put("updated_at", System.currentTimeMillis()) }
        db().update("kiosk_notes", cv, "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun pinNote(id: Long, pinned: Boolean) {
        val cv = ContentValues().apply { put("pinned", if (pinned) 1 else 0); put("updated_at", System.currentTimeMillis()) }
        db().update("kiosk_notes", cv, "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun deleteNote(id: Long) {
        db().delete("kiosk_notes", "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun listNotes(onlyEnabled: Boolean = false): List<NoteItem> {
        val out = ArrayList<NoteItem>()
        val w = if (onlyEnabled) " WHERE enabled=1" else ""
        db().rawQuery(
            "SELECT id,title,body,time_label,kind,pinned,enabled,sort_order,updated_at FROM kiosk_notes$w ORDER BY pinned DESC, sort_order DESC, id DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(NoteItem(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5) != 0, c.getInt(6) != 0, c.getInt(7), c.getLong(8)))
            }
        }
        return out
    }

    fun notesJson(): JSONArray = JSONArray().apply { listNotes().forEach { put(it.toJson()) } }

    // ------------------------------------------------------------------ Folders & Tree Path Resolver
    fun resolveTreeUriToPath(uri: Uri): String? {
        try {
            if ("file" == uri.scheme) return uri.path
            val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
            val parts = docId.split(":")
            val type = parts[0]
            val rel = if (parts.size > 1) parts[1] else ""
            val base = if ("primary".equals(type, ignoreCase = true)) {
                Environment.getExternalStorageDirectory().absolutePath
            } else {
                "/storage/$type"
            }
            val candidate = if (rel.isEmpty()) base else "$base/$rel"
            if (File(candidate).isDirectory) return candidate
        } catch (_: Exception) {
        }
        return null
    }

    @Synchronized
    fun addFolder(kind0: String, pathOrUri: String, customLabel: String = ""): Folder? {
        val kind = if (kind0.equals("video", true)) "video" else "photo"
        val cleanPath = if (pathOrUri.startsWith("content://")) {
            resolveTreeUriToPath(Uri.parse(pathOrUri)) ?: pathOrUri
        } else {
            pathOrUri.trim()
        }
        if (cleanPath.isEmpty()) return null
        val f = File(cleanPath)
        val label = customLabel.trim().ifEmpty { f.name.ifEmpty { cleanPath } }
        val cv = ContentValues().apply {
            put("kind", kind)
            put("path", cleanPath)
            put("label", label)
            put("enabled", 1)
            put("added_at", System.currentTimeMillis())
        }
        val id = db().insertWithOnConflict("media_folders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        rescanFolderInternal(id, kind, cleanPath)
        bumpSeq()
        return listFolders().firstOrNull { it.path == cleanPath }
    }

    @Synchronized
    fun removeFolder(id: Long) {
        db().delete("playlist_items", "folder_id=?", arrayOf(id.toString()))
        db().delete("media_folders", "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun toggleFolder(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        db().update("media_folders", cv, "id=?", arrayOf(id.toString()))
        db().execSQL("UPDATE playlist_items SET enabled=? WHERE folder_id=?", arrayOf(if (enabled) 1 else 0, id))
        bumpSeq()
    }

    @Synchronized
    fun listFolders(kindFilter: String = ""): List<Folder> {
        val out = ArrayList<Folder>()
        val sql = if (kindFilter.isNotEmpty()) "SELECT id,kind,path,label,enabled,added_at FROM media_folders WHERE kind=? ORDER BY id DESC"
        else "SELECT id,kind,path,label,enabled,added_at FROM media_folders ORDER BY id DESC"
        val args = if (kindFilter.isNotEmpty()) arrayOf(kindFilter) else null
        db().rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(Folder(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0, c.getLong(5)))
            }
        }
        return out
    }

    fun foldersJson(): JSONArray = JSONArray().apply { listFolders().forEach { put(it.toJson()) } }

    private fun scanDirRecursive(dir: File, exts: Set<String>, depth: Int, out: MutableList<File>) {
        if (depth > 2 || !dir.isDirectory || !dir.canRead()) return
        val entries = dir.listFiles() ?: return
        entries.sortBy { it.name.lowercase() }
        for (e in entries) {
            if (e.name.startsWith(".")) continue
            if (e.isDirectory) {
                scanDirRecursive(e, exts, depth + 1, out)
            } else if (e.isFile && e.extension.lowercase() in exts) {
                out.add(e)
            }
        }
    }

    private fun rescanFolderInternal(folderId: Long, kind: String, path: String): Int {
        val dir = File(path)
        if (!dir.isDirectory) return 0
        val exts = if (kind == "video") VIDEO_EXTS else PHOTO_EXTS
        val found = ArrayList<File>()
        scanDirRecursive(dir, exts, 0, found)

        val d = db()
        var order = nextSortOrder()
        val now = System.currentTimeMillis()
        for (f in found) {
            val cv = ContentValues().apply {
                put("kind", kind)
                put("uri", f.absolutePath)
                put("title", f.name)
                put("folder_id", folderId)
                put("sort_order", order++)
                put("enabled", 1)
                put("added_at", now)
            }
            d.insertWithOnConflict("playlist_items", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
        return found.size
    }

    @Synchronized
    fun rescanAllFolders(): Int {
        var total = 0
        val folders = listFolders()
        for (fd in folders) {
            if (!fd.enabled) continue
            total += rescanFolderInternal(fd.id, fd.kind, fd.path)
        }
        // Clean dead local paths belonging to folders
        val items = listPlaylist()
        for (it in items) {
            if (it.folderId > 0 && !it.uri.contains("://") && !File(it.uri).isFile) {
                db().delete("playlist_items", "id=?", arrayOf(it.id.toString()))
            }
        }
        bumpSeq()
        return total
    }

    // ------------------------------------------------------------------ Playlist Items
    private fun nextSortOrder(): Int {
        db().rawQuery("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM playlist_items", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 1
        }
    }

    @Synchronized
    fun addPlaylistItem(kind0: String, uri: String, title0: String = ""): MediaItem? {
        val clean = uri.trim()
        if (clean.isEmpty()) return null
        val kind = if (kind0.equals("video", true) || File(clean).extension.lowercase() in VIDEO_EXTS) "video" else "photo"
        val title = title0.trim().ifEmpty { clean.substringAfterLast('/').ifEmpty { clean } }
        val cv = ContentValues().apply {
            put("kind", kind)
            put("uri", clean)
            put("title", title)
            put("folder_id", 0)
            put("sort_order", nextSortOrder())
            put("enabled", 1)
            put("added_at", System.currentTimeMillis())
        }
        db().insertWithOnConflict("playlist_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        bumpSeq()
        return listPlaylist().firstOrNull { it.uri == clean }
    }

    @Synchronized
    fun setItemEnabled(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        db().update("playlist_items", cv, "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun deletePlaylistItem(id: Long) {
        db().delete("playlist_items", "id=?", arrayOf(id.toString()))
        bumpSeq()
    }

    @Synchronized
    fun clearPlaylist() {
        db().delete("playlist_items", null, null)
        bumpSeq()
    }

    @Synchronized
    fun listPlaylist(kindFilter: String = "", onlyEnabled: Boolean = false): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        if (kindFilter == "photo" || kindFilter == "video") {
            where.add("kind=?")
            args.add(kindFilter)
        }
        if (onlyEnabled) where.add("enabled=1")
        val wSql = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        db().rawQuery(
            "SELECT id,kind,uri,title,folder_id,sort_order,enabled,added_at FROM playlist_items$wSql ORDER BY sort_order ASC, id ASC",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(MediaItem(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getInt(5), c.getInt(6) != 0, c.getLong(7)))
            }
        }
        return out
    }

    fun playlistJson(kindFilter: String = ""): JSONArray = JSONArray().apply { listPlaylist(kindFilter).forEach { put(it.toJson()) } }

    /** Returns active playback queue honoring kioskMode (photo / video / mixed) + Inbox fallback if empty. */
    fun kioskQueue(): List<MediaItem> {
        val mode = kioskMode()
        val filter = if (mode == "photo" || mode == "video") mode else ""
        var list = listPlaylist(filter, onlyEnabled = true)
        if (list.isEmpty()) {
            val fallback = ArrayList<MediaItem>()
            try {
                val files = Store.folder.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
                var fid = -1L
                for (f in files) {
                    val ext = f.extension.lowercase()
                    val k = when {
                        ext in PHOTO_EXTS -> "photo"
                        ext in VIDEO_EXTS -> "video"
                        else -> continue
                    }
                    if (filter.isNotEmpty() && k != filter) continue
                    fallback.add(MediaItem(fid--, k, f.absolutePath, f.name, 0L, fallback.size, true, f.lastModified()))
                }
            } catch (_: Exception) {
            }
            list = fallback
        }
        return if (kioskShuffle()) list.shuffled() else list
    }

    // ------------------------------------------------------------------ Storage Directory Browser (Remote/Local Folder Picker)
    fun browseDirectories(path0: String): JSONObject {
        val rootExt = Environment.getExternalStorageDirectory()
        val target = if (path0.isBlank()) rootExt else File(path0)
        val cur = if (target.isDirectory && target.canRead()) target else rootExt
        val dirs = JSONArray()
        try {
            val list = cur.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name.lowercase() } ?: emptyList()
            for (d in list.take(120)) {
                var photos = 0
                var videos = 0
                try {
                    d.listFiles()?.forEach { f ->
                        if (f.isFile) {
                            val ext = f.extension.lowercase()
                            if (ext in PHOTO_EXTS) photos++
                            else if (ext in VIDEO_EXTS) videos++
                        }
                    }
                } catch (_: Exception) {
                }
                dirs.put(JSONObject().put("name", d.name).put("path", d.absolutePath).put("photos", photos).put("videos", videos))
            }
        } catch (_: Exception) {
        }
        val roots = JSONArray()
        roots.put(JSONObject().put("name", "Internal Storage").put("path", rootExt.absolutePath))
        roots.put(JSONObject().put("name", "LocalDrop Inbox").put("path", Store.folder.absolutePath))
        try {
            File("/storage").listFiles()?.filter { it.isDirectory && it.canRead() && it.name != "emulated" && it.name != "self" }?.forEach {
                roots.put(JSONObject().put("name", "SD/USB (${it.name})").put("path", it.absolutePath))
            }
        } catch (_: Exception) {
        }
        return JSONObject()
            .put("current", cur.absolutePath)
            .put("parent", cur.parentFile?.takeIf { it.canRead() }?.absolutePath ?: "")
            .put("roots", roots)
            .put("dirs", dirs)
    }

    // ------------------------------------------------------------------ Database-Backed Command Queue
    @Synchronized
    fun enqueueCommand(action: String, params: JSONObject = JSONObject()): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("action", action)
            put("params", params.toString())
            put("status", "pending")
            put("result", "")
            put("created_at", now)
            put("updated_at", now)
        }
        val id = db().insert("command_queue", null, cv)
        bumpSeq()
        synchronized(queueLock) {
            queueLock.notifyAll()
        }
        return id
    }

    @Synchronized
    fun queueJson(limit: Int = 25): JSONArray {
        val a = JSONArray()
        db().rawQuery("SELECT id,action,params,status,result,created_at,updated_at FROM command_queue ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                a.put(JSONObject()
                    .put("id", c.getLong(0))
                    .put("action", c.getString(1))
                    .put("params", c.getString(2))
                    .put("status", c.getString(3))
                    .put("result", c.getString(4))
                    .put("created_at", c.getLong(5))
                    .put("updated_at", c.getLong(6)))
            }
        }
        return a
    }

    private fun nextPendingRow(): Triple<Long, String, String>? {
        synchronized(this) {
            db().rawQuery("SELECT id,action,params FROM command_queue WHERE status='pending' ORDER BY id ASC LIMIT 1", null).use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(0)
                val act = c.getString(1)
                val params = c.getString(2)
                val cv = ContentValues().apply { put("status", "running"); put("updated_at", System.currentTimeMillis()) }
                db().update("command_queue", cv, "id=?", arrayOf(id.toString()))
                return Triple(id, act, params)
            }
        }
    }

    private fun finishRow(id: Long, status: String, result: String) {
        synchronized(this) {
            val cv = ContentValues().apply {
                put("status", status)
                put("result", result.take(500))
                put("updated_at", System.currentTimeMillis())
            }
            db().update("command_queue", cv, "id=?", arrayOf(id.toString()))
            // Prune old completed entries cleanly beyond last 60
            db().execSQL("DELETE FROM command_queue WHERE id NOT IN (SELECT id FROM command_queue ORDER BY id DESC LIMIT 60)")
            bumpSeq()
        }
    }

    private fun processNextPending(): Boolean {
        val row = nextPendingRow() ?: return false
        val (id, action, paramsStr) = row
        val ctx = appCtx
        if (ctx == null) {
            finishRow(id, "error", "appCtx null")
            return true
        }
        try {
            val params = try { JSONObject(paramsStr) } catch (_: Exception) { JSONObject() }
            val res = CommandRouter.onCommand(ctx, action, params)
            finishRow(id, if (res.ok) "done" else "error", res.payload.toString())
        } catch (e: Exception) {
            finishRow(id, "error", e.toString())
        }
        return true
    }

    fun snapshotJson(): JSONObject = JSONObject()
        .put("seq", seq)
        .put("config", configJson())
        .put("folders", foldersJson())
        .put("playlist", playlistJson())
        .put("notes", notesJson())
        .put("queue", queueJson(15))
}
