package com.localdrop.tv

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Module 7: Unified WebSocket / HTTP Command Router (Part 5 + Part 6).
 * All commands from the HTML Studio Controller go through one central dispatcher:
 *   onCommand(ctx, action, params) -> executes cleanly on ActiveDisplay.
 */
object CommandRouter {
    data class Result(val ok: Boolean, val payload: JSONObject)

    @Volatile var onServerRestartRequested: (() -> Unit)? = null
    @Volatile var onDisplayModeChanged: (() -> Unit)? = null

    fun onCommand(ctx: Context, action0: String, params: JSONObject): Result {
        val action = action0.trim().lowercase()
        val st = DisplayController.state
        return when (action) {
            // ------------------------------------------------------------------ TV Studio actions
            "open_app", "launch" -> {
                val target = params.optString("package", params.optString("target", ""))
                val disp = params.optString("display", "")
                val (ok, err) = Input.launch(target, disp)
                Result(ok, JSONObject().put("action", "open_app").put("ok", ok).put("err", err).put("display", st.displayId))
            }
            "open_gallery" -> {
                val img = params.optString("image", params.optString("url", ""))
                StudioStageActivity.launchGallery(ctx, img)
                Result(true, JSONObject().put("action", "open_gallery").put("ok", true).put("image", img).put("display", st.displayId))
            }
            "play_video" -> {
                val url = params.optString("url", params.optString("video", ""))
                StudioStageActivity.launchVideo(ctx, url)
                Result(true, JSONObject().put("action", "play_video").put("ok", true).put("url", url).put("display", st.displayId))
            }
            "show_overlay" -> {
                val visible = params.optBoolean("visible", true)
                val title = params.optString("title", params.optString("text", ""))
                val sub = params.optString("subtitle", "")
                if (visible) StudioOverlay.showLowerThird(title, sub) else StudioOverlay.hideLowerThird()
                Result(true, JSONObject().put("action", "show_overlay").put("ok", true).put("visible", visible).put("display", st.displayId))
            }
            "hide_overlay" -> {
                StudioOverlay.hideLowerThird()
                Result(true, JSONObject().put("action", "hide_overlay").put("ok", true))
            }
            "media_control", "media" -> {
                val cmd = params.optString("command", params.optString("cmd", "playpause"))
                Input.media(cmd)
                Result(true, JSONObject().put("action", "media_control").put("ok", true).put("command", cmd))
            }

            // ------------------------------------------------------------------ Server & Settings actions
            "get_status" -> {
                Result(true, JSONObject()
                    .put("action", "get_status")
                    .put("ok", true)
                    .put("mode", st.mode)
                    .put("display", st.displayId)
                    .put("width", st.width)
                    .put("height", st.height)
                    .put("control_mode", Cfg.controlMode)
                    .put("default_input", Cfg.defaultInputMode)
                    .put("quality", Cfg.qualityName())
                    .put("port", Cfg.activePort)
                    .put("ip", Util.ip())
                    .put("clients", ServerService.wsClientsCount)
                    .put("root", RootBridge.alive)
                    .put("set_display_id", RootBridge.supportsDisplayId)
                    .put("capture_mode", Screen.mode)
                    .put("screen", Screen.running)
                    .put("error", Cfg.lastError))
            }
            "set_quality" -> {
                val q = params.optString("quality", "")
                if (q.isNotEmpty()) Cfg.setQualityByName(q)
                else if (params.has("level")) Cfg.quality = params.optInt("level", 1)
                Screen.applyQuality()
                onDisplayModeChanged?.invoke()
                Result(true, JSONObject().put("action", "set_quality").put("ok", true).put("quality", Cfg.qualityName()))
            }
            "set_control_mode" -> {
                val m = params.optString("mode", Cfg.MODE_AUTO)
                Cfg.controlMode = m
                DisplayController.refresh(forceNotify = true)
                onDisplayModeChanged?.invoke()
                Result(true, JSONObject().put("action", "set_control_mode").put("ok", true).put("control_mode", Cfg.controlMode))
            }
            "switch_display" -> {
                val next = when (Cfg.controlMode) {
                    Cfg.MODE_PHONE -> Cfg.MODE_DEX
                    Cfg.MODE_DEX -> Cfg.MODE_PHONE
                    else -> if (st.mode == "dex") Cfg.MODE_PHONE else Cfg.MODE_DEX
                }
                Cfg.controlMode = next
                DisplayController.refresh(forceNotify = true)
                onDisplayModeChanged?.invoke()
                Result(true, JSONObject().put("action", "switch_display").put("ok", true).put("control_mode", Cfg.controlMode))
            }
            "dpad", "remote" -> {
                val k = params.optString("key", params.optString("dir", "ok"))
                Input.handle(JSONObject().put("action", "dpad").put("key", k))
                Result(true, JSONObject().put("action", "dpad").put("ok", true).put("key", k).put("display", st.displayId))
            }
            "show_qr" -> {
                QrOverlayManager.showEverywhere(ctx)
                Result(true, JSONObject().put("action", "show_qr").put("ok", true).put("url", QrOverlayManager.currentUrl()))
            }
            "restart_server" -> {
                onServerRestartRequested?.invoke() ?: run {
                    ctx.startService(Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_RESTART))
                }
                Result(true, JSONObject().put("action", "restart_server").put("ok", true))
            }

            // ------------------------------------------------------------------ Live Remote Input actions
            else -> {
                val copy = JSONObject(params.toString())
                copy.put("action", action)
                Input.handle(copy)
                Result(true, JSONObject().put("action", action).put("ok", true))
            }
        }
    }
}
