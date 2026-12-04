package com.localdrop.tv

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.res.ColorStateList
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
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Responsive UI components with consistent spacing, borders, and dark styling for Phone & DeX. */
object Ui {
    val BG = Color.rgb(8, 16, 26)
    val CARD = Color.rgb(15, 29, 43)
    val CARD2 = Color.rgb(24, 43, 62)
    val BORDER = Color.rgb(38, 65, 92)
    val INPUT_BG = Color.rgb(10, 22, 34)
    val ACCENT = Color.rgb(14, 165, 233)
    val ACCENT_DIM = Color.argb(42, 14, 165, 233)
    val GREEN = Color.rgb(34, 197, 94)
    val GREEN_DIM = Color.argb(38, 34, 197, 94)
    val RED = Color.rgb(239, 68, 68)
    val RED_DIM = Color.argb(38, 239, 68, 68)
    val AMBER = Color.rgb(245, 158, 11)
    val AMBER_DIM = Color.argb(38, 245, 158, 11)
    val TEXT = Color.rgb(236, 243, 250)
    val MUTED = Color.rgb(148, 170, 192)

    val main = Handler(Looper.getMainLooper())

    fun isDexDisplay(ctx: Context): Boolean {
        return try {
            val did = Util.currentDisplayId(ctx)
            if (did != android.view.Display.DEFAULT_DISPLAY) return true
            (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) ==
                android.content.res.Configuration.UI_MODE_TYPE_DESK
        } catch (_: Exception) {
            false
        }
    }

    fun textScale(ctx: Context): Float = try {
        if (isDexDisplay(ctx)) Cfg.dexTextScale else Cfg.phoneTextScale
    } catch (_: Exception) {
        1.0f
    }

    fun scaledSp(ctx: Context, sp: Float): Float = (sp * textScale(ctx)).coerceIn(9f, 44f)

    fun dp(ctx: Context, v: Int): Int = Math.round(v * ctx.resources.displayMetrics.density)

    fun screenWdp(ctx: Context): Int = ctx.resources.configuration.screenWidthDp
    fun isWide(ctx: Context): Boolean = screenWdp(ctx) >= 620
    fun isDesktop(ctx: Context): Boolean = screenWdp(ctx) >= 880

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

    fun card(ctx: Context, pad: Int = 14, strokeColor: Int = BORDER): LinearLayout {
        val l = vbox(ctx, pad)
        l.background = round(CARD, dp(ctx, 14).toFloat(), dp(ctx, 1).coerceAtLeast(1), strokeColor)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(ctx, 5), 0, dp(ctx, 5))
        l.layoutParams = lp
        return l
    }

    fun section(ctx: Context, title: String): TextView {
        val t = text(ctx, title, 13f, ACCENT, true)
        t.setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 4))
        return t
    }

    fun divider(ctx: Context): View {
        val v = View(ctx)
        v.setBackgroundColor(BORDER)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1).coerceAtLeast(1))
        lp.setMargins(0, dp(ctx, 6), 0, dp(ctx, 6))
        v.layoutParams = lp
        return v
    }

    fun text(ctx: Context, s: CharSequence, size: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = s
        t.textSize = scaledSp(ctx, size)
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        t.setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
        return t
    }

    fun pill(ctx: Context, label: CharSequence, bgColor: Int, textColor: Int, strokeColor: Int = 0): TextView {
        val t = TextView(ctx)
        t.text = label
        t.textSize = scaledSp(ctx, 12f)
        t.setTextColor(textColor)
        t.setTypeface(t.typeface, Typeface.BOLD)
        t.background = round(bgColor, dp(ctx, 99).toFloat(), if (strokeColor != 0) dp(ctx, 1).coerceAtLeast(1) else 0, strokeColor)
        t.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
        t.gravity = Gravity.CENTER
        return t
    }

    fun button(
        ctx: Context,
        label: CharSequence,
        color: Int = ACCENT,
        strokeColor: Int = if (color == CARD2 || color == CARD) BORDER else 0,
        onClick: () -> Unit,
    ): Button {
        val b = Button(ctx)
        b.text = label
        b.isAllCaps = false
        b.textSize = scaledSp(ctx, 14f)
        b.setTextColor(Color.WHITE)
        b.minHeight = dp(ctx, 42)
        b.minimumHeight = dp(ctx, 42)
        b.minWidth = 0
        b.minimumWidth = 0
        b.background = round(color, dp(ctx, 10).toFloat(), if (strokeColor != 0) dp(ctx, 1).coerceAtLeast(1) else 0, strokeColor)
        b.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
        b.setOnClickListener { onClick() }
        return b
    }

    fun inputField(
        ctx: Context,
        hint: String,
        initial: String = "",
        password: Boolean = false,
        singleLine: Boolean = true,
    ): EditText {
        val e = EditText(ctx)
        e.hint = hint
        e.setText(initial)
        e.setSingleLine(singleLine)
        if (!singleLine) e.minLines = 3
        e.textSize = scaledSp(ctx, 14f)
        e.setTextColor(TEXT)
        e.setHintTextColor(MUTED)
        if (password) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        e.background = round(INPUT_BG, dp(ctx, 10).toFloat(), dp(ctx, 1).coerceAtLeast(1), BORDER)
        e.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(ctx, 4), 0, dp(ctx, 6))
        e.layoutParams = lp
        return e
    }

    fun switchRow(
        ctx: Context,
        title: String,
        subtitle: String = "",
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ): LinearLayout {
        val row = hbox(ctx)
        row.setPadding(0, dp(ctx, 6), 0, dp(ctx, 6))
        val col = vbox(ctx)
        col.addView(text(ctx, title, 14f, TEXT, true))
        if (subtitle.isNotEmpty()) {
            col.addView(text(ctx, subtitle, 12f, MUTED))
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
            it.marginEnd = dp(ctx, 10)
        })
        val sw = Switch(ctx)
        sw.isChecked = checked
        if (Build.VERSION.SDK_INT >= 23) {
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            sw.thumbTintList = ColorStateList(states, intArrayOf(ACCENT, MUTED))
            sw.trackTintList = ColorStateList(states, intArrayOf(ACCENT_DIM, BORDER))
        }
        sw.setOnCheckedChangeListener { _, v -> onChange(v) }
        row.setOnClickListener { sw.toggle() }
        row.addView(sw)
        return row
    }

    /** Arranges cards in 2 columns on wide/DeX screens and 1 column on narrow phones. */
    fun grid2(ctx: Context, cards: List<View>): LinearLayout {
        val wrap = vbox(ctx)
        if (!isWide(ctx) || cards.size <= 1) {
            for (v in cards) wrap.addView(v)
            return wrap
        }
        var i = 0
        while (i < cards.size) {
            val row = hbox(ctx)
            row.gravity = Gravity.TOP
            val c1 = cards[i]
            val lp1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp1.setMargins(dp(ctx, 5), dp(ctx, 5), dp(ctx, 5), dp(ctx, 5))
            c1.layoutParams = lp1
            row.addView(c1)
            if (i + 1 < cards.size) {
                val c2 = cards[i + 1]
                val lp2 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp2.setMargins(dp(ctx, 5), dp(ctx, 5), dp(ctx, 5), dp(ctx, 5))
                c2.layoutParams = lp2
                row.addView(c2)
            } else {
                val spacer = View(ctx)
                val lp2 = LinearLayout.LayoutParams(0, 1, 1f)
                lp2.setMargins(dp(ctx, 5), 0, dp(ctx, 5), 0)
                row.addView(spacer, lp2)
            }
            wrap.addView(row)
            i += 2
        }
        return wrap
    }

    fun full(v: View, top: Int = 4): View {
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(v.context, top), 0, dp(v.context, 4))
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
        val box = vbox(act, 16)
        val e = inputField(act, hint, initial, password, true)
        box.addView(e)
        AlertDialog.Builder(act)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> done(e.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun multiPrompt(act: Activity, title: String, hint: String, done: (String) -> Unit) {
        val box = vbox(act, 16)
        val e = inputField(act, hint, "", false, false)
        e.gravity = Gravity.TOP or Gravity.START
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

    fun sendFiles(ctx: Context, h: Host, uris: List<Uri>, onDone: ((Int) -> Unit)? = null) {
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
            if (onDone != null) Ui.main.post { onDone(ok) }
        }, "send-files").start()
    }
}
