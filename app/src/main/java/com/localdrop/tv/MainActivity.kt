package com.localdrop.tv

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object {
        const val EXTRA_AUTO = "auto"
        private const val REQ_PROJ = 11
        private const val REQ_STORAGE = 12
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var auto = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        Store.init(this)
        Input.init(this)
        auto = intent?.getBooleanExtra(EXTRA_AUTO, false) == true
        buildUi()
        if (auto) startAll()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            auto = true
            startAll()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh.run()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(20), dp(20), dp(20))
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL

        fun text(s: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE): TextView {
            val t = TextView(this)
            t.text = s
            t.textSize = size
            t.setTextColor(color)
            if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
            t.setPadding(0, dp(6), 0, dp(6))
            root.addView(t)
            return t
        }

        fun button(label: Int, onClick: () -> Unit): Button {
            val b = Button(this)
            b.setText(label)
            b.isAllCaps = false
            b.setOnClickListener { onClick() }
            root.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return b
        }

        text(getString(R.string.title), 26f, true, Color.rgb(14, 165, 233))
        text(getString(R.string.subtitle), 14f, false, Color.rgb(180, 196, 210))

        status = text("", 16f)
        status.setTextIsSelectable(true)
        status.setBackgroundColor(Color.rgb(16, 32, 46))
        status.setPadding(dp(12), dp(12), dp(12), dp(12))

        button(R.string.btn_start) { startAll() }
        button(R.string.btn_access) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
            }
        }
        button(R.string.btn_storage) { askStorage() }
        button(R.string.btn_open) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${Cfg.PORT}/")))
            } catch (_: Exception) {
            }
        }
        button(R.string.btn_stop) {
            Screen.stop()
            startService(Intent(this, ServerService::class.java).setAction(ServerService.ACT_STOP))
        }

        text(getString(R.string.device_name), 14f, true)
        val name = EditText(this)
        name.setText(Cfg.name)
        name.setSingleLine()
        root.addView(name)

        text(getString(R.string.password), 14f, true)
        val pass = EditText(this)
        pass.setText(Cfg.password)
        pass.setSingleLine()
        pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        root.addView(pass)

        val autoBox = CheckBox(this)
        autoBox.setText(R.string.autostart)
        autoBox.setTextColor(Color.WHITE)
        autoBox.isChecked = Cfg.autostart
        autoBox.setOnCheckedChangeListener { _, v -> Cfg.autostart = v }
        root.addView(autoBox)

        button(R.string.save) {
            Cfg.name = name.text.toString()
            Cfg.password = pass.text.toString()
            Toast.makeText(this, R.string.saved, Toast.LENGTH_LONG).show()
        }

        val sv = ScrollView(this)
        sv.setBackgroundColor(Color.rgb(7, 17, 26))
        sv.addView(root)
        setContentView(sv)
        root.gravity = Gravity.START
    }

    private val refresh: Runnable = object : Runnable {
        override fun run() {
            val ip = Util.ip()
            val sb = StringBuilder()
            val on = ServerService.http?.running == true
            sb.append(getString(if (on) R.string.st_server_on else R.string.st_server_off)).append('\n')
            sb.append(getString(if (Screen.running) R.string.st_screen_on else R.string.st_screen_off)).append('\n')
            sb.append(getString(if (Input.available) R.string.st_input_on else R.string.st_input_off)).append("\n\n")
            sb.append(getString(R.string.st_open_from)).append('\n')
            sb.append("http://").append(ip).append(':').append(Cfg.PORT).append('\n')
            sb.append("http://").append(Cfg.mdnsHost()).append(':').append(Cfg.PORT).append("\n\n")
            sb.append(getString(R.string.st_folder)).append('\n').append(Store.folder.absolutePath)
            val err = ServerService.http?.error ?: ""
            if (err.isNotEmpty()) sb.append("\n\n").append(err)
            status.text = sb.toString()
            ui.postDelayed(this, 1000)
        }
    }

    private fun startAll() {
        ServerService.start(this, Intent(this, ServerService::class.java).setAction(ServerService.ACT_START))
        if (!Screen.running) {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            try {
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
            } catch (_: Exception) {
            }
        } else if (auto) {
            moveTaskToBack(true)
        }
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Store.reinit(this)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJ && resultCode == RESULT_OK && data != null) {
            ServerService.start(this, Intent(this, ServerService::class.java)
                .setAction(ServerService.ACT_PROJ)
                .putExtra(ServerService.EXTRA_CODE, resultCode)
                .putExtra(ServerService.EXTRA_DATA, data))
            if (auto) moveTaskToBack(true)
        }
    }
}
