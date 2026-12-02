package com.localdrop.tv

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * Received (and sent) items: files and text messages, newest first,
 * grouped by category (image, video, audio, document, app, archive, text, other).
 */
object Db {
    class Item(
        val id: Long,
        val kind: String,        // "file" | "text"
        val dir: String,         // "in" | "out"
        val name: String,
        val path: String,
        val size: Long,
        val mime: String,
        val category: String,
        val sender: String,
        val ip: String,
        val ts: Long,
        val text: String,
        val seen: Boolean,
    )

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "localdrop_tv.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, dir TEXT NOT NULL, " +
                    "name TEXT, path TEXT, size INTEGER DEFAULT 0, mime TEXT, category TEXT, sender TEXT, ip TEXT, " +
                    "ts INTEGER NOT NULL, text TEXT, seen INTEGER DEFAULT 0)"
            )
            db.execSQL("CREATE INDEX items_ts ON items(ts DESC)")
            db.execSQL("CREATE INDEX items_cat ON items(category)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    private var helper: Helper? = null
    @Volatile var seq = 0
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (helper == null) helper = Helper(ctx.applicationContext)
    }

    private fun db(): SQLiteDatabase = helper!!.writableDatabase

    @Synchronized
    fun addFile(f: File, sender: String, ip: String, dir: String = "in"): Long {
        val (cat, _) = Store.classify(f.name)
        val v = ContentValues()
        v.put("kind", "file")
        v.put("dir", dir)
        v.put("name", f.name)
        v.put("path", f.absolutePath)
        v.put("size", f.length())
        v.put("mime", Store.mime(f.name))
        v.put("category", cat)
        v.put("sender", sender)
        v.put("ip", ip)
        v.put("ts", System.currentTimeMillis())
        v.put("seen", if (dir == "in") 0 else 1)
        return db().insert("items", null, v).also { seq++ }
    }

    @Synchronized
    fun addSentFile(name: String, size: Long, to: String, ip: String): Long {
        val (cat, _) = Store.classify(name)
        val v = ContentValues()
        v.put("kind", "file")
        v.put("dir", "out")
        v.put("name", name)
        v.put("path", "")
        v.put("size", size)
        v.put("mime", Store.mime(name))
        v.put("category", cat)
        v.put("sender", to)
        v.put("ip", ip)
        v.put("ts", System.currentTimeMillis())
        v.put("seen", 1)
        return db().insert("items", null, v).also { seq++ }
    }

    @Synchronized
    fun addText(text: String, sender: String, ip: String, dir: String = "in"): Long {
        val v = ContentValues()
        v.put("kind", "text")
        v.put("dir", dir)
        v.put("name", text.take(60))
        v.put("category", "text")
        v.put("sender", sender)
        v.put("ip", ip)
        v.put("ts", System.currentTimeMillis())
        v.put("text", text)
        v.put("seen", if (dir == "in") 0 else 1)
        return db().insert("items", null, v).also { seq++ }
    }

    /** category: "all", "out" (sent), or one category name. */
    @Synchronized
    fun list(category: String, search: String, limit: Int = 500): List<Item> {
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        when (category) {
            "all" -> where.add("dir='in'")
            "out" -> where.add("dir='out'")
            else -> {
                where.add("dir='in'")
                where.add("category=?")
                args.add(category)
            }
        }
        if (search.isNotBlank()) {
            where.add("(name LIKE ? OR text LIKE ? OR sender LIKE ?)")
            val q = "%" + search.trim() + "%"
            args.add(q)
            args.add(q)
            args.add(q)
        }
        val out = ArrayList<Item>()
        val c = db().query("items", null, where.joinToString(" AND "), args.toTypedArray(), null, null, "ts DESC", limit.toString())
        c.use {
            while (it.moveToNext()) {
                out.add(Item(
                    it.getLong(it.getColumnIndexOrThrow("id")),
                    it.getString(it.getColumnIndexOrThrow("kind")) ?: "file",
                    it.getString(it.getColumnIndexOrThrow("dir")) ?: "in",
                    it.getString(it.getColumnIndexOrThrow("name")) ?: "",
                    it.getString(it.getColumnIndexOrThrow("path")) ?: "",
                    it.getLong(it.getColumnIndexOrThrow("size")),
                    it.getString(it.getColumnIndexOrThrow("mime")) ?: "",
                    it.getString(it.getColumnIndexOrThrow("category")) ?: "other",
                    it.getString(it.getColumnIndexOrThrow("sender")) ?: "",
                    it.getString(it.getColumnIndexOrThrow("ip")) ?: "",
                    it.getLong(it.getColumnIndexOrThrow("ts")),
                    it.getString(it.getColumnIndexOrThrow("text")) ?: "",
                    it.getInt(it.getColumnIndexOrThrow("seen")) != 0,
                ))
            }
        }
        return out
    }

    /** Number of received items per category (and "all", "out"). */
    @Synchronized
    fun counts(): Map<String, Int> {
        val m = HashMap<String, Int>()
        db().rawQuery("SELECT category, COUNT(*) FROM items WHERE dir='in' GROUP BY category", null).use {
            var total = 0
            while (it.moveToNext()) {
                m[it.getString(0) ?: "other"] = it.getInt(1)
                total += it.getInt(1)
            }
            m["all"] = total
        }
        db().rawQuery("SELECT COUNT(*) FROM items WHERE dir='out'", null).use {
            if (it.moveToNext()) m["out"] = it.getInt(0)
        }
        return m
    }

    @Synchronized
    fun unseen(): Int = db().rawQuery("SELECT COUNT(*) FROM items WHERE dir='in' AND seen=0", null).use {
        if (it.moveToNext()) it.getInt(0) else 0
    }

    @Synchronized
    fun markAllSeen() {
        val v = ContentValues()
        v.put("seen", 1)
        db().update("items", v, "seen=0", null)
    }

    @Synchronized
    fun updateFileLocation(id: Long, newName: String, newPath: String) {
        val (cat, _) = Store.classify(newName)
        val v = ContentValues()
        v.put("name", newName)
        v.put("path", newPath)
        v.put("mime", Store.mime(newName))
        v.put("category", cat)
        db().update("items", v, "id=?", arrayOf(id.toString()))
        seq++
    }

    @Synchronized
    fun delete(id: Long, deleteFile: Boolean) {
        if (deleteFile) {
            db().query("items", arrayOf("path"), "id=?", arrayOf(id.toString()), null, null, null).use {
                if (it.moveToNext()) {
                    val p = it.getString(0) ?: ""
                    if (p.isNotEmpty()) File(p).delete()
                }
            }
        }
        db().delete("items", "id=?", arrayOf(id.toString()))
        seq++
    }
}
