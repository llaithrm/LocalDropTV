package com.localdrop.tv

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Module 7: Unified WebSocket / HTTP / SQLite Command Router (Part 5 + Studio DB + Kiosk).
 * Real-time controls run directly via WebSocket/Input; state-heavy Studio/Kiosk actions
 * synchronize with SQLite StudioDb so state survives restarts & multiple controller phones.
 */
object CommandRouter {
    data class Result(val ok: Boolean, val payload: JSONObject)

    @Volatile var onServerRestartRequested: (() -> Unit)? = null
    @Volatile var onDisplayModeChanged: (() -> Unit)? = null

    fun onCommand(ctx: Context, action0: String, params: JSONObject, tid: Long = 0L): Result {
        val action = action0.trim().lowercase()
        val st = DisplayController.state
        val dispLbl = "${st.mode}:D${st.displayId}(${st.width}x${st.height})"
        if (action !in setOf("move", "move_abs", "mouse", "touch", "scroll", "get_status", "ping")) {
            BlackBox.record("I", "CMD", "Router exec: $action", "display" to st.displayId, "mode" to st.mode)
        }
        val res = when (action) {
            // ------------------------------------------------------------------ TV Studio & Kiosk actions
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
            "kiosk_start" -> {
                params.optString("kiosk_mode", "").takeIf { it.isNotEmpty() }?.let { StudioDb.setConfig("kiosk_mode", it) }
                StudioDb.setConfig("kiosk_enabled", "1")
                StudioDb.setConfig("kiosk_state", "playing")
                val itemId = params.optLong("item_id", -1L)
                StudioStageActivity.launchKiosk(ctx, itemId)
                Result(true, JSONObject().put("action", "kiosk_start").put("ok", true).put("display", st.displayId))
            }
            "kiosk_stop" -> {
                StudioDb.setConfig("kiosk_enabled", "0")
                StudioDb.setConfig("kiosk_state", "stopped")
                StudioStageActivity.handleMediaCommand("stop")
                Result(true, JSONObject().put("action", "kiosk_stop").put("ok", true))
            }
            "kiosk_pause" -> {
                StudioStageActivity.handleMediaCommand("pause")
                Result(true, JSONObject().put("action", "kiosk_pause").put("ok", true))
            }
            "kiosk_resume" -> {
                StudioStageActivity.handleMediaCommand("resume")
                Result(true, JSONObject().put("action", "kiosk_resume").put("ok", true))
            }
            "kiosk_next" -> {
                if (!StudioStageActivity.handleMediaCommand("next")) StudioStageActivity.launchKiosk(ctx)
                Result(true, JSONObject().put("action", "kiosk_next").put("ok", true))
            }
            "kiosk_prev" -> {
                if (!StudioStageActivity.handleMediaCommand("prev")) StudioStageActivity.launchKiosk(ctx)
                Result(true, JSONObject().put("action", "kiosk_prev").put("ok", true))
            }
            "kiosk_play_item" -> {
                val id = params.optLong("id", params.optLong("item_id", -1L))
                StudioDb.setConfig("kiosk_state", "playing")
                if (!StudioStageActivity.jumpToItem(id)) StudioStageActivity.launchKiosk(ctx, id)
                Result(true, JSONObject().put("action", "kiosk_play_item").put("ok", true).put("id", id))
            }
            "add_folder" -> {
                val f = StudioDb.addFolder(
                    params.optString("kind", "photo"),
                    params.optString("path", ""),
                    params.optString("label", "")
                )
                Result(f != null, JSONObject().put("action", "add_folder").put("ok", f != null).put("folder", f?.toJson() ?: JSONObject()))
            }
            "remove_folder" -> {
                StudioDb.removeFolder(params.optLong("id", -1L))
                Result(true, JSONObject().put("action", "remove_folder").put("ok", true))
            }
            "toggle_folder" -> {
                StudioDb.toggleFolder(params.optLong("id", -1L), params.optBoolean("enabled", true))
                Result(true, JSONObject().put("action", "toggle_folder").put("ok", true))
            }
            "rescan_folders" -> {
                val count = StudioDb.rescanAllFolders()
                Result(true, JSONObject().put("action", "rescan_folders").put("ok", true).put("scanned", count))
            }
            "add_media_item" -> {
                val it = StudioDb.addPlaylistItem(params.optString("kind", "photo"), params.optString("uri", ""), params.optString("title", ""))
                Result(it != null, JSONObject().put("action", "add_media_item").put("ok", it != null))
            }
            "toggle_media_item" -> {
                StudioDb.setItemEnabled(params.optLong("id", -1L), params.optBoolean("enabled", true))
                Result(true, JSONObject().put("action", "toggle_media_item").put("ok", true))
            }
            "delete_media_item" -> {
                StudioDb.deletePlaylistItem(params.optLong("id", -1L))
                Result(true, JSONObject().put("action", "delete_media_item").put("ok", true))
            }
            "set_kiosk_config", "db_apply_settings" -> {
                StudioDb.setConfigBulk(params)
                StudioStageActivity.refreshBoardIfOpen()
                Result(true, JSONObject().put("action", action).put("ok", true).put("config", StudioDb.configJson()))
            }
            "show_board" -> {
                StudioDb.setConfig("kiosk_state", "playing")
                StudioDb.setConfig("board_enabled", "1")
                StudioStageActivity.launchBoard(ctx)
                Result(true, JSONObject().put("action", "show_board").put("ok", true).put("display", st.displayId))
            }
            "add_note" -> {
                val note = StudioDb.addOrUpdateNote(
                    params.optLong("id", -1L),
                    params.optString("title", params.optString("text", "")),
                    params.optString("body", ""),
                    params.optString("time_label", params.optString("time", "")),
                    params.optString("kind", "note"),
                    params.optBoolean("pinned", false),
                )
                StudioStageActivity.refreshBoardIfOpen()
                Result(note != null, JSONObject().put("action", "add_note").put("ok", note != null).put("note", note?.toJson() ?: JSONObject()))
            }
            "toggle_note" -> {
                StudioDb.toggleNote(params.optLong("id", -1L), params.optBoolean("enabled", true))
                StudioStageActivity.refreshBoardIfOpen()
                Result(true, JSONObject().put("action", "toggle_note").put("ok", true))
            }
            "pin_note" -> {
                StudioDb.pinNote(params.optLong("id", -1L), params.optBoolean("pinned", true))
                StudioStageActivity.refreshBoardIfOpen()
                Result(true, JSONObject().put("action", "pin_note").put("ok", true))
            }
            "delete_note" -> {
                StudioDb.deleteNote(params.optLong("id", -1L))
                StudioStageActivity.refreshBoardIfOpen()
                Result(true, JSONObject().put("action", "delete_note").put("ok", true))
            }
            "show_overlay" -> {
                val visible = params.optBoolean("visible", true)
                val title = params.optString("title", params.optString("text", ""))
                val sub = params.optString("subtitle", "")
                StudioDb.setConfig("lower_third_title", title)
                StudioDb.setConfig("lower_third_subtitle", sub)
                StudioDb.setConfig("lower_third_visible", if (visible) "1" else "0")
                if (visible) StudioOverlay.showLowerThird(title, sub) else StudioOverlay.hideLowerThird()
                Result(true, JSONObject().put("action", "show_overlay").put("ok", true).put("visible", visible).put("display", st.displayId))
            }
            "hide_overlay" -> {
                StudioDb.setConfig("lower_third_visible", "0")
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
                    .put("priv_mode", RootBridge.privMode)
                    .put("uid", RootBridge.uid)
                    .put("adb_connected", AdbBridge.connected)
                    .put("input", InputService.inst != null)
                    .put("auto_force_restart", Cfg.autoForceRestart)
                    .put("heal_count", Cfg.healCount)
                    .put("last_heal_reason", Cfg.lastHealReason)
                    .put("set_display_id", RootBridge.supportsDisplayId)
                    .put("capture_mode", Screen.mode)
                    .put("screen", Screen.running)
                    .put("kiosk_state", StudioDb.getConfig("kiosk_state", "stopped"))
                    .put("db_seq", StudioDb.seq)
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
                Input.handle(JSONObject().put("action", "dpad").put("key", k), tid)
                return Result(true, JSONObject().put("action", "dpad").put("ok", true).put("key", k).put("display", st.displayId).put("tid", tid))
            }
            "show_qr" -> {
                QrOverlayManager.showEverywhere(ctx)
                Result(true, JSONObject().put("action", "show_qr").put("ok", true).put("url", QrOverlayManager.currentUrl()).put("display", st.displayId))
            }
            "restart_server" -> {
                onServerRestartRequested?.invoke() ?: run {
                    ctx.startService(Intent(ctx, ServerService::class.java).setAction(ServerService.ACT_RESTART))
                }
                Result(true, JSONObject().put("action", "restart_server").put("ok", true))
            }
            "force_restart" -> {
                val reopen = params.optBoolean("reopen_ui", false)
                kotlin.concurrent.thread(isDaemon = true) {
                    try { Thread.sleep(200) } catch (_: Exception) {}
                    SelfHeal.forceRestartProcess(ctx, "router_force_restart", reopenUi = reopen, manual = true)
                }
                Result(true, JSONObject().put("action", "force_restart").put("ok", true).put("restarting", true))
            }
            "adb_connect" -> {
                val host = params.optString("host", Cfg.adbHost)
                val port = params.optInt("port", Cfg.adbPort)
                Cfg.adbHost = host
                Cfg.adbPort = port
                val (ok, msg) = AdbBridge.connect(host, port)
                if (ok) {
                    RootBridge.startViaAdbNow()
                    Screen.ensureStartedForActiveDisplay(ctx)
                    onDisplayModeChanged?.invoke()
                }
                Result(ok, JSONObject().put("action", "adb_connect").put("ok", ok).put("msg", msg).put("priv_mode", RootBridge.privMode))
            }
            "adb_exec", "run_custom_cmd" -> {
                val id = params.optString("id", "")
                val found = if (id.isNotEmpty()) AdbBridge.listCustomCommands().firstOrNull { it.id == id } else null
                val mode = found?.mode ?: params.optString("mode", "adb")
                val cmd = found?.command ?: params.optString("cmd", params.optString("command", ""))
                val res = AdbBridge.executeAny(ctx, mode, cmd)
                Result(res.ok, res.toJson().put("action", action))
            }

            // ------------------------------------------------------------------ Live Remote Input actions
            else -> {
                val copy = JSONObject(params.toString())
                copy.put("action", action)
                Input.handle(copy, tid)
                return Result(true, JSONObject().put("action", action).put("ok", true).put("tid", tid))
            }
        }
        if (tid > 0L) {
            val stWord = if (res.ok) "ok" else "failed"
            val rsn = if (res.ok) "CommandRouter -> ${res.payload.optString("action", action)} ok"
            else "CommandRouter FAILED: ${res.payload.optString("err", "error")}"
            BlackBox.updateTraceRouting(tid, dispLbl, "", "router")
            BlackBox.finishTrace(tid, stWord, rsn, "router", res.payload.toString().take(120))
        }
        return res
    }
}
