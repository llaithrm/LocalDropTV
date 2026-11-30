package com.localdrop.tv

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Small helpers for building the (code-only) interface in one dark style. */
object Ui {
    val BG = Color.rgb(7, 17, 26)
    val CARD = Color.rgb(16, 32, 46)
    val CARD2 = Color.rgb(24, 44, 62)
    val ACCENT = Color.rgb(14, 165, 233)
    val GREEN = Color.rgb(34, 197, 94)
    val RED = Color.rgb(239, 68, 68)
    val AMBER = Color.rgb(245, 158, 11)
    val TEXT = Color.rgb(234, 242, 248)
    val MUTED = Color.rgb(148, 170, 190)

    val main = Handler(Looper.getMainLooper())

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun round(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = radius
        if (stroke > 0) g.setStroke(stroke, strokeColor)
        return g
    }

    fun vbox(ctx: Context, pad: Int = 0): LinearLayout {
        val l = LinearLayout(ctx)
        l.orientation = LinearLayout.VERTICAL
        val p = dp(ctx, pad)
        l.setPadding(p, p, p, p)
        return l
    }

    fun hbox(ctx: Context): LinearLayout {
        val l = LinearLayout(ctx)
        l.orientation = LinearLayout.HORIZONTAL
        l.gravity = Gravity.CENTER_VERTICAL
        return l
    }

    fun card(ctx: Context): LinearLayout {
        val l = vbox(ctx, 14)
        l.background = round(CARD, dp(ctx, 14).toFloat())
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(ctx, 6), 0, dp(ctx, 6))
        l.layoutParams = lp
        return l
    }

    fun text(ctx: Context, s: CharSequence, size: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = s
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        t.setPadding(0, dp(ctx, 3), 0, dp(ctx, 3))
        return t
    }

    fun button(ctx: Context, label: CharSequence, color: Int = ACCENT, onClick: () -> Unit): Button {
        val b = Button(ctx)
        b.text = label
        b.isAllCaps = false
        b.textSize = 15f
        b.setTextColor(Color.WHITE)
        b.background = round(color, dp(ctx, 10).toFloat())
        b.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
        b.setOnClickListener { onClick() }
        return b
    }

    fun full(v: View, top: Int = 4): View {
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, Ui.dp(v.context, top), 0, Ui.dp(v.context, 4))
        v.layoutParams = lp
        return v
    }

    fun weight(v: View, w: Float = 1f, margin: Int = 3): View {
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w)
        val m = dp(v.context, margin)
        lp.setMargins(m, m, m, m)
        v.layoutParams = lp
        return v
    }

    fun toast(ctx: Context, msg: CharSequence) {
        main.post { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
    }

    fun size(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> String.format("%.1f KB", b / 1024.0)
        b < 1024L * 1024 * 1024 -> String.format("%.1f MB", b / 1048576.0)
        else -> String.format("%.2f GB", b / 1073741824.0)
    }

    /** Text / password prompt. */
    fun prompt(act: Activity, title: String, hint: String, password: Boolean, initial: String = "", done: (String) -> Unit) {
        val e = EditText(act)
        e.hint = hint
        e.setText(initial)
        e.setSingleLine(true)
        if (password) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val box = vbox(act, 18)
        box.addView(e)
        AlertDialog.Builder(act)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> done(e.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun multiPrompt(act: Activity, title: String, hint: String, done: (String) -> Unit) {
        val e = EditText(act)
        e.hint = hint
        e.minLines = 3
        e.gravity = Gravity.TOP or Gravity.START
        val box = vbox(act, 18)
        box.addView(e)
        AlertDialog.Builder(act)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> done(e.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Sends picked files to a host in the background, with a progress notification. */
object Transfer {
    private const val CH = "transfer"
    private var nid = 5000

    fun sendFiles(ctx: Context, h: Host, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = ctx.applicationContext
        val id = synchronized(this) { ++nid }
        Thread({
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, app.getString(R.string.notif_transfer_channel), NotificationManager.IMPORTANCE_LOW))
            }
            fun note(title: String, text: String, p: Int, ongoing: Boolean) {
                val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CH) else @Suppress("DEPRECATION") Notification.Builder(app)
                b.setSmallIcon(R.drawable.ic_app).setContentTitle(title).setContentText(text).setOngoing(ongoing)
                if (p >= 0) b.setProgress(100, p, false)
                nm.notify(id, b.build())
            }
            var ok = 0
            for ((i, u) in uris.withIndex()) {
                val name = Net.nameOf(app, u).first
                val title = app.getString(R.string.sending_to, h.name) + "  (${i + 1}/${uris.size})"
                try {
                    val r = Net.upload(app, h, u) { sent, total ->
                        note(title, name + "  " + Ui.size(sent) + " / " + Ui.size(total), if (total > 0) (sent * 100 / total).toInt() else 0, true)
                    }
                    if (r != null) ok++
                } catch (_: Exception) {
                }
            }
            val done = app.getString(R.string.sent_done, ok, uris.size, h.name)
            note(done, "", -1, false)
            Ui.toast(app, done)
        }, "send-files").start()
    }
}
