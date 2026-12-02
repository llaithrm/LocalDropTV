package com.localdrop.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService

/** In-app preview, move/export, external open, share, and LAN forwarding for received files. */
object FileOps {
    private val timeFmt = SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.US)

    fun copyText(ctx: Context, txt: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("LocalDrop", txt))
        Ui.toast(ctx, ctx.getString(R.string.copied))
    }

    fun openExternal(ctx: Context, f: File, mimeHint: String = "") {
        val mime = mimeHint.ifEmpty { Store.mime(f.name) }
        try {
            val u = LocalFileProvider.uriFor(ctx, f)
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(u, mime)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: Exception) {
            Ui.toast(ctx, ctx.getString(R.string.inbox_no_app))
        }
    }

    fun shareExternal(ctx: Context, f: File, mimeHint: String = "") {
        val mime = mimeHint.ifEmpty { Store.mime(f.name) }
        try {
            val u = LocalFileProvider.uriFor(ctx, f)
            ctx.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, u)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    ctx.getString(R.string.share),
                )
            )
        } catch (_: Exception) {
            Ui.toast(ctx, ctx.getString(R.string.inbox_no_app))
        }
    }

    fun previewItem(
        act: Activity,
        it: Db.Item,
        bg: ExecutorService,
        hostsProvider: () -> List<Host>,
        ensureAccess: (Host) -> Boolean,
        onSaveAs: (Db.Item) -> Unit,
        onRefresh: () -> Unit,
    ) {
        if (it.kind == "text") {
            val box = Ui.vbox(act, 14)
            box.setBackgroundColor(Ui.BG)
            val sv = ScrollView(act)
            val tv = Ui.text(act, it.text, 15f, Ui.TEXT)
            tv.setTextIsSelectable(true)
            sv.addView(tv)
            box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(act, 240)))
            AlertDialog.Builder(act)
                .setTitle(it.sender)
                .setView(box)
                .setPositiveButton(R.string.copy) { _, _ -> copyText(act, it.text) }
                .setNeutralButton(R.string.send_to_dev) { _, _ ->
                    pickHost(act, hostsProvider()) { h ->
                        bg.execute {
                            val ok = ensureAccess(h) && Net.sendText(h, it.text)
                            if (ok) Db.addText(it.text, h.name, h.ip, "out")
                            Ui.toast(act, act.getString(if (ok) R.string.sent_ok else R.string.send_failed))
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val f = File(it.path)
        if (it.path.isEmpty() || !f.isFile) {
            Ui.toast(act, act.getString(R.string.inbox_missing))
            return
        }

        val root = Ui.vbox(act, 12)
        root.setBackgroundColor(Ui.BG)
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL

        val meta = act.getString(
            R.string.file_info,
            it.mime.ifEmpty { Store.mime(f.name) },
            Ui.size(f.length()),
            it.sender,
            timeFmt.format(Date(it.ts)),
            f.absolutePath,
        )
        val infoCard = Ui.card(act, 10)
        infoCard.addView(Ui.text(act, meta, 12f, Ui.MUTED))

        var videoView: VideoView? = null
        var copyPayload: String? = null

        when {
            it.category == "image" -> {
                val iv = ImageView(act)
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                iv.background = Ui.round(Ui.INPUT_BG, Ui.dp(act, 10).toFloat(), 1, Ui.BORDER)
                val h = Ui.dp(act, 300)
                root.addView(iv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
                bg.execute {
                    val b = try {
                        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(f.absolutePath, o)
                        var s = 1
                        while (o.outWidth / s > 1400 || o.outHeight / s > 1400) s *= 2
                        BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
                    } catch (_: Exception) {
                        null
                    }
                    if (b != null) Ui.main.post { iv.setImageBitmap(b) }
                }
            }
            it.category == "video" || it.category == "audio" -> {
                val frame = FrameLayout(act)
                frame.background = Ui.round(android.graphics.Color.BLACK, Ui.dp(act, 10).toFloat(), 1, Ui.BORDER)
                val vv = VideoView(act)
                val mc = MediaController(act)
                mc.setAnchorView(vv)
                vv.setMediaController(mc)
                vv.setVideoURI(LocalFileProvider.uriFor(act, f))
                vv.setOnPreparedListener { mp ->
                    try {
                        mp.isLooping = false
                        vv.start()
                    } catch (_: Exception) {
                    }
                }
                vv.setOnErrorListener { _, _, _ ->
                    Ui.toast(act, act.getString(R.string.preview_no_inline))
                    true
                }
                videoView = vv
                val h = if (it.category == "video") Ui.dp(act, 280) else Ui.dp(act, 120)
                frame.addView(vv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
                root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
            }
            Store.canTextPreview(f) -> {
                val sv = ScrollView(act)
                sv.background = Ui.round(Ui.INPUT_BG, Ui.dp(act, 10).toFloat(), 1, Ui.BORDER)
                val tv = Ui.text(act, "…", 12f, Ui.TEXT)
                tv.typeface = Typeface.MONOSPACE
                tv.setTextIsSelectable(true)
                tv.setPadding(Ui.dp(act, 10), Ui.dp(act, 10), Ui.dp(act, 10), Ui.dp(act, 10))
                sv.addView(tv)
                root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(act, 280)))
                bg.execute {
                    val txt = try {
                        FileInputStream(f).use { s ->
                            val b = ByteArray(minOf(f.length(), 256 * 1024L).toInt().coerceAtLeast(1))
                            var n = 0
                            while (n < b.size) {
                                val k = s.read(b, n, b.size - n)
                                if (k < 0) break
                                n += k
                            }
                            String(b, 0, n, Charsets.UTF_8) + if (f.length() > 256 * 1024L) "\n\n... (256KB)" else ""
                        }
                    } catch (e: Exception) {
                        e.toString()
                    }
                    copyPayload = txt
                    Ui.main.post { tv.text = txt }
                }
            }
            else -> {
                val box = Ui.card(act, 12)
                box.addView(Ui.text(act, act.getString(R.string.preview_no_inline), 13f, Ui.MUTED))
                root.addView(box)
            }
        }

        root.addView(infoCard)

        val dlg = AlertDialog.Builder(act)
            .setTitle(f.name)
            .setView(root)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        val row1 = Ui.hbox(act)
        row1.addView(Ui.weight(Ui.button(act, act.getString(R.string.open), Ui.ACCENT) { openExternal(act, f, it.mime) }))
        row1.addView(Ui.weight(Ui.button(act, act.getString(R.string.move_file), Ui.CARD2) {
            dlg.dismiss()
            moveDialog(act, it, bg, onSaveAs, onRefresh)
        }))
        root.addView(row1)

        val row2 = Ui.hbox(act)
        row2.addView(Ui.weight(Ui.button(act, act.getString(R.string.send_to_dev), Ui.CARD2) {
            sendFileToDevice(act, f, bg, hostsProvider(), ensureAccess)
        }))
        row2.addView(Ui.weight(Ui.button(act, act.getString(R.string.share), Ui.CARD2) { shareExternal(act, f, it.mime) }))
        if (copyPayload != null || Store.canTextPreview(f)) {
            row2.addView(Ui.weight(Ui.button(act, act.getString(R.string.copy), Ui.CARD2) {
                copyPayload?.let { t -> copyText(act, t) }
            }))
        }
        root.addView(row2)

        dlg.setOnDismissListener {
            try {
                videoView?.stopPlayback()
            } catch (_: Exception) {
            }
        }
        dlg.show()
    }

    fun itemMenu(
        act: Activity,
        it: Db.Item,
        bg: ExecutorService,
        hostsProvider: () -> List<Host>,
        ensureAccess: (Host) -> Boolean,
        onSaveAs: (Db.Item) -> Unit,
        onRefresh: () -> Unit,
    ) {
        val opts = ArrayList<Pair<String, () -> Unit>>()
        opts.add(act.getString(R.string.preview) to { previewItem(act, it, bg, hostsProvider, ensureAccess, onSaveAs, onRefresh) })
        if (it.kind == "text") {
            opts.add(act.getString(R.string.copy) to { copyText(act, it.text) })
            opts.add(act.getString(R.string.send_to_dev) to {
                pickHost(act, hostsProvider()) { h ->
                    bg.execute {
                        val ok = ensureAccess(h) && Net.sendText(h, it.text)
                        if (ok) Db.addText(it.text, h.name, h.ip, "out")
                        Ui.toast(act, act.getString(if (ok) R.string.sent_ok else R.string.send_failed))
                    }
                }
            })
        } else if (it.path.isNotEmpty() && File(it.path).isFile) {
            val f = File(it.path)
            opts.add(act.getString(R.string.open) to { openExternal(act, f, it.mime) })
            opts.add(act.getString(R.string.move_file) to { moveDialog(act, it, bg, onSaveAs, onRefresh) })
            opts.add(act.getString(R.string.save_as) to { onSaveAs(it) })
            opts.add(act.getString(R.string.send_to_dev) to { sendFileToDevice(act, f, bg, hostsProvider(), ensureAccess) })
            opts.add(act.getString(R.string.share) to { shareExternal(act, f, it.mime) })
        }
        opts.add(act.getString(R.string.remove_from_list) to { Db.delete(it.id, false); onRefresh() })
        if (it.kind == "file" && it.path.isNotEmpty()) {
            opts.add(act.getString(R.string.delete_file) to {
                AlertDialog.Builder(act).setMessage(act.getString(R.string.delete_confirm, it.name))
                    .setPositiveButton(R.string.delete_file) { _, _ -> Db.delete(it.id, true); onRefresh() }
                    .setNegativeButton(android.R.string.cancel, null).show()
            })
        }
        AlertDialog.Builder(act)
            .setTitle(if (it.kind == "text") it.text.take(40) else it.name)
            .setItems(opts.map { o -> o.first }.toTypedArray()) { _, w -> opts[w].second() }
            .show()
    }

    @Suppress("DEPRECATION")
    fun moveDialog(act: Activity, it: Db.Item, bg: ExecutorService, onSaveAs: (Db.Item) -> Unit, onMoved: () -> Unit) {
        val src = File(it.path)
        if (!src.isFile) {
            Ui.toast(act, act.getString(R.string.inbox_missing))
            return
        }
        val folders = listOf(
            "Download/LocalDrop" to Store.folder,
            "Downloads" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Documents" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "Pictures" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "Movies" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "Music" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
        )
        val labels = folders.map { it.first }.toMutableList()
        labels.add(act.getString(R.string.save_as))
        AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.move_file))
            .setItems(labels.toTypedArray()) { _, idx ->
                if (idx == folders.size) {
                    onSaveAs(it)
                    return@setItems
                }
                val dir = folders[idx].second
                bg.execute {
                    val dst = moveFileToDir(act, src, dir)
                    if (dst != null) {
                        Db.updateFileLocation(it.id, dst.name, dst.absolutePath)
                        Ui.toast(act, act.getString(R.string.moved_ok, dst.parent ?: dir.name))
                        Ui.main.post { onMoved() }
                    } else {
                        Ui.toast(act, act.getString(R.string.move_failed))
                    }
                }
            }
            .show()
    }

    private fun uniqueIn(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (true) {
            f = File(dir, "$stem ($i)$ext")
            if (!f.exists()) return f
            i++
        }
    }

    fun moveFileToDir(ctx: Context, src: File, dir: File): File? {
        return try {
            dir.mkdirs()
            if (!dir.isDirectory) return null
            val dst = uniqueIn(dir, src.name)
            if (src.canonicalFile == dst.canonicalFile) return dst
            val ok = src.renameTo(dst) || run {
                FileInputStream(src).use { ins ->
                    FileOutputStream(dst).use { out ->
                        ins.copyTo(out, 256 * 1024)
                    }
                }
                dst.isFile && dst.length() == src.length() && src.delete()
            }
            if (ok && dst.isFile) {
                try {
                    MediaScannerConnection.scanFile(ctx.applicationContext, arrayOf(dst.absolutePath), null, null)
                } catch (_: Exception) {
                }
                dst
            } else null
        } catch (_: Exception) {
            null
        }
    }

    fun copyToSafUri(ctx: Context, src: File, dstUri: Uri): Boolean {
        return try {
            ctx.contentResolver.openOutputStream(dstUri)?.use { out ->
                FileInputStream(src).use { ins -> ins.copyTo(out, 256 * 1024) }
            } != null
        } catch (_: Exception) {
            false
        }
    }

    fun pickHost(act: Activity, hosts: List<Host>, onPick: (Host) -> Unit) {
        val list = hosts.sortedWith(compareByDescending<Host> { it.online }.thenBy { it.name })
        if (list.isEmpty()) {
            Ui.toast(act, act.getString(R.string.no_online_devs))
            return
        }
        val names = list.map { (if (it.online) "\uD83D\uDFE2 " else "\u26AA ") + "${it.name} (${it.ip})" }.toTypedArray()
        AlertDialog.Builder(act)
            .setTitle(R.string.send_to_dev)
            .setItems(names) { _, w -> onPick(list[w]) }
            .show()
    }

    fun sendFileToDevice(act: Activity, f: File, bg: ExecutorService, hosts: List<Host>, ensureAccess: (Host) -> Boolean) {
        pickHost(act, hosts) { h ->
            val u = LocalFileProvider.uriFor(act, f)
            bg.execute {
                if (ensureAccess(h)) Transfer.sendFiles(act, h, listOf(u))
            }
        }
    }
}
