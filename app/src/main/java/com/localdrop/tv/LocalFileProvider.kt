package com.localdrop.tv

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Serves received / moved files to external viewers and share sheets via safe content:// URIs. */
class LocalFileProvider : ContentProvider() {
    companion object {
        const val AUTH = "com.localdrop.tv.files"

        fun uriFor(ctx: Context, f: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(AUTH)
            .appendQueryParameter("path", f.absolutePath)
            .build()
    }

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File? {
        val raw = uri.getQueryParameter("path") ?: return null
        val f = try {
            File(raw).canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (!f.isFile) return null
        val roots = ArrayList<File>()
        try {
            roots.add(Store.folder.canonicalFile)
        } catch (_: Exception) {
        }
        try {
            @Suppress("DEPRECATION")
            Environment.getExternalStorageDirectory()?.canonicalFile?.let { roots.add(it) }
        } catch (_: Exception) {
        }
        context?.filesDir?.let { try { roots.add(it.canonicalFile) } catch (_: Exception) {} }
        context?.getExternalFilesDir(null)?.let { try { roots.add(it.canonicalFile) } catch (_: Exception) {} }
        val fp = f.path
        val allowed = roots.any { r ->
            val rp = r.path
            fp == rp || fp.startsWith(rp + File.separator)
        }
        return if (allowed) f else null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val f = resolve(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { null }
        for (i in cols.indices) {
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> row[i] = f.name
                OpenableColumns.SIZE -> row[i] = f.length()
            }
        }
        c.addRow(row)
        return c
    }

    override fun getType(uri: Uri): String {
        val f = resolve(uri) ?: return "application/octet-stream"
        return Store.mime(f.name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = resolve(uri) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
