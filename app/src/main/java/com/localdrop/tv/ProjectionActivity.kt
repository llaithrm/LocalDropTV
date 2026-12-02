package com.localdrop.tv

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Display

/**
 * Helper activity that can be launched on a chosen display (Phone or DeX) so
 * MediaProjection's system prompt opens on that display and captures its dimensions.
 */
class ProjectionActivity : Activity() {
    companion object {
        const val EXTRA_DISPLAY = "display_id"
        private const val REQ_PROJ = 101
    }

    private var targetDisplay = Display.DEFAULT_DISPLAY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.init(this)
        targetDisplay = intent.getIntExtra(EXTRA_DISPLAY, Util.currentDisplayId(this))
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
        } catch (e: Exception) {
            Ui.toast(this, e.message ?: "Screen capture unavailable")
            finish()
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJ && resultCode == RESULT_OK && data != null) {
            val did = if (targetDisplay >= 0) targetDisplay else Util.currentDisplayId(this)
            ServerService.start(
                this,
                Intent(this, ServerService::class.java)
                    .setAction(ServerService.ACT_PROJ)
                    .putExtra(ServerService.EXTRA_CODE, resultCode)
                    .putExtra(ServerService.EXTRA_DATA, data)
                    .putExtra(ServerService.EXTRA_DISPLAY, did),
            )
        }
        finish()
    }
}
