package com.localdrop.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * HTTP + WebSocket API for LocalDrop TV Studio.
 * All control & Studio commands dispatch through CommandRouter targeting DisplayController.state.
 */
class Api(private val ctx: Context) {
    companion object {
        class WsClient(val out: OutputStream, val lock: Any)
        private val wsClients = CopyOnWriteArrayList<WsClient>()
        private val wsBroadcastExec = java.util.concurrent.Executors.newSingleThreadExecutor()

        fun clientCount(): Int = wsClients.size

        fun broadcastWs(obj: JSONObject) {
            if (wsClients.isEmpty()) {
                ServerService.wsClientsCount = 0
                return
            }
            val payload = obj.toString().toByteArray(Charsets.UTF_8)
            wsBroadcastExec.execute {
                for (c in wsClients) {
                    try {
                        synchronized(c.lock) { Ws.send(c.out, payload, 1) }
                    } catch (_: Exception) {
                        wsClients.remove(c)
                    }
                }
                ServerService.wsClientsCount = wsClients.size
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var pageCache: ByteArray? = null

    private fun page(): ByteArray {
        pageCache?.let { return it }
        val b = ctx.assets.open("localdrop.html").use { it.readBytes() }
        pageCache = b
        return b
    }

    private fun cid(r: Req): String = (r.h("x-cid").ifEmpty { r.q("cid") }).take(48)

    /** Name of who sent something: the native app sends X-Name, the web page polls /api/state. */
    private fun senderName(r: Req, me: String): String {
        val xn = Http.dec(r.h("x-name")).trim()
        if (xn.isNotEmpty() && !r.isLocal && me.isNotEmpty()) Store.touchDevice(me, r.ip, xn.take(36), Http.dec(r.h("x-type")))
        if (r.isLocal) return Cfg.name
        return Store.dev(me)?.name ?: xn.ifEmpty { r.ip }
    }

    private fun authorized(r: Req): Boolean {
        val t = Cfg.authToken()
        if (t.isEmpty() || r.isLocal) return true
        return r.h("x-auth") == t || r.q("auth") == t
    }

    fun handle(r: Req) {
        try {
            when (r.method) {
                "GET", "HEAD" -> get(r)
                "POST" -> post(r)
                "DELETE" -> delete(r)
                "OPTIONS" -> {
                    Http.head(r, 204, null, 0, mapOf("Access-Control-Allow-Origin" to "*",
                        "Access-Control-Allow-Headers" to "*", "Access-Control-Allow-Methods" to "GET, POST, DELETE"))
                    r.out.flush()
                }
                else -> Http.err(r, 400, "bad method")
            }
        } catch (e: Exception) {
            try {
                Http.err(r, 500, e.toString())
            } catch (_: Exception) {
            }
        }
    }

    // ================================================================== GET
    private fun get(r: Req) {
        val p = r.path
        when (p) {
            "/api/ping" -> {
                val vol = Input.volumeInfo(ctx)
                val st = DisplayController.state
                return Http.json(r, JSONObject()
                    .put("app", "localdrop").put("name", Cfg.name).put("v", 5).put("ver", Cfg.VERSION)
                    .put("pid", android.os.Process.myPid()).put("admin", RootBridge.alive).put("mdns", Cfg.mdnsHost())
                    .put("port", Cfg.activePort).put("studio", true).put("hotspot", "").put("platform", "android")
                    .put("screen", Screen.running).put("capture_mode", Screen.mode).put("input", Input.available).put("h264", Screen.running)
                    .put("auth", Cfg.password.isNotEmpty()).put("sw", st.width).put("sh", st.height)
                    .put("mode", st.mode).put("display", st.displayId).put("display_id", st.displayId)
                    .put("width", st.width).put("height", st.height)
                    .put("control_mode", Cfg.controlMode).put("default_input", Cfg.defaultInputMode)
                    .put("quality", Cfg.qualityName()).put("clients", ServerService.wsClientsCount)
                    .put("root", RootBridge.alive).put("set_display_id", RootBridge.supportsDisplayId)
                    .put("priv_mode", RootBridge.privMode).put("uid", RootBridge.uid)
                    .put("adb_connected", AdbBridge.connected).put("adb_host", Cfg.adbHost).put("adb_port", Cfg.adbPort)
                    .put("auto_force_restart", Cfg.autoForceRestart).put("heal_count", Cfg.healCount)
                    .put("last_heal_reason", Cfg.lastHealReason)
                    .put("phone_text_scale", Cfg.phoneTextScale.toDouble())
                    .put("dex_text_scale", Cfg.dexTextScale.toDouble())
                    .put("touch_multi_display", RootBridge.supportsDisplayId || android.os.Build.VERSION.SDK_INT >= 30)
                    .put("dex_pad", Cfg.dexPadMode).put("dex_active", st.mode == "dex")
                    .put("error", Cfg.lastError)
                    .put("kiosk_state", StudioDb.getConfig("kiosk_state", "stopped"))
                    .put("db_seq", StudioDb.seq)
                    .put("deep_trace", Cfg.deepTrace)
                    .put("vol", vol[0]).put("vol_max", vol[1]).put("muted", vol[2] != 0)
                    .put("cid", Cfg.cid), cors = true)
            }
            "/", "/index.html" -> return Http.bytes(r, 200, page(), "text/html; charset=utf-8")
            "/favicon.ico" -> return Http.bytes(r, 204, ByteArray(0), "image/x-icon")
            "/finder.html" -> {
                val headers = if (r.q("dl") == "1") {
                    mapOf("Content-Disposition" to "attachment; filename=\"localdrop_finder.html\"")
                } else emptyMap()
                return Http.bytes(r, 200, buildFinderHtml().toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", headers)
            }
            "/manifest.json", "/sw.js", "/icon.svg", "/api/qr" -> return Http.err(r, 404, "not found")
            "/api/server-info" -> {
                val st = DisplayController.state
                return Http.json(r, JSONObject().put("title", Cfg.name).put("host", Cfg.name)
                    .put("ip", Util.ip()).put("port", Cfg.activePort).put("url", "http://${Util.ip()}:${Cfg.activePort}")
                    .put("mode", st.mode).put("display", st.displayId).put("width", st.width).put("height", st.height)
                    .put("mdns", Cfg.mdnsHost()), cors = true)
            }
        }
        if (!authorized(r)) return Http.json(r, JSONObject().put("error", "auth_required").put("auth_required", true), 401)

        when {
            p == "/api/info" -> {
                val ips = org.json.JSONArray()
                for (ip in Util.ips()) ips.put(ip)
                if (ips.length() == 0) ips.put("127.0.0.1")
                val st = DisplayController.state
                Http.json(r, JSONObject().put("ips", ips).put("ssid", Util.ssid(ctx)).put("port", Cfg.activePort)
                    .put("local", r.isLocal).put("host", Cfg.name)
                    .put("mode", st.mode).put("display", st.displayId).put("width", st.width).put("height", st.height)
                    .put("folder", if (r.isLocal) Store.folder.absolutePath else JSONObject.NULL)
                    .put("mdns", Cfg.mdnsHost()).put("admin", RootBridge.alive).put("kinds", JSONObject())
                    .put("ver", Cfg.VERSION).put("peer_ip", if (r.isLocal) "" else Util.ip()))
            }
            p == "/api/state" -> state(r)
            p == "/api/apps" -> Http.json(r, JSONObject()
                .put("apps", Input.appsList(ctx))
                .put("dex_pad", Cfg.dexPadMode)
                .put("display_id", DisplayController.state.displayId)
                .put("mode", DisplayController.state.mode))
            p == "/api/studio/db" -> Http.json(r, StudioDb.snapshotJson())
            p == "/api/studio/browse-dirs" -> Http.json(r, StudioDb.browseDirectories(r.q("path")))
            p == "/api/blackbox" -> Http.json(r, BlackBox.snapshotJson(ctx))
            p == "/api/blackbox/download" -> Http.bytes(
                r,
                200,
                BlackBox.buildReportText(ctx).toByteArray(Charsets.UTF_8),
                "text/plain; charset=utf-8",
                mapOf("Content-Disposition" to "attachment; filename=\"localdrop_blackbox.txt\""),
            )
            p == "/api/finder/download" -> Http.bytes(
                r,
                200,
                buildFinderHtml().toByteArray(Charsets.UTF_8),
                "text/html; charset=utf-8",
                mapOf("Content-Disposition" to "attachment; filename=\"localdrop_finder.html\""),
            )
            p == "/api/thumb" -> serveThumb(r)
            p == "/api/app-icon" -> serveAppIcon(r)
            p == "/api/preview" -> preview(r)
            p == "/api/clipboard" -> Http.json(r, JSONObject().put("os_text", getClipboard()).put("history", Store.clipsJson()))
            p == "/api/remote/ws" -> remoteWs(r)
            p == "/api/remote/screen-ws" -> screenWs(r)
            p == "/api/remote/h264-ws" -> h264Ws(r)
            p == "/api/remote/stream" -> mjpeg(r)
            p == "/api/remote/screen" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val f = Screen.current() ?: Screen.next(-1, 1500) ?: return Http.err(r, 503, "no screen")
                Http.bytes(r, 200, Screen.jpeg(f, r.q("q", "55").toIntOrNull() ?: 55), "image/jpeg")
            }
            p == "/api/settings" -> Http.json(r, JSONObject().put("settings", Store.publicSettings()
                .put("access_password", if (r.isLocal) Cfg.password else ""))
                .put("stats", JSONObject().put("devices", Store.devicesJson().length()).put("files", Store.filesJson("", true).length()).put("messages", 0)))
            p == "/api/settings/advanced" -> Http.json(r, advancedStatusJson())
            p == "/api/admin/status" -> Http.json(r, JSONObject().put("ver", Cfg.VERSION).put("admin", RootBridge.alive)
                .put("mdns", Cfg.mdnsHost()).put("port", Cfg.activePort).put("studio", true).put("background", true)
                .put("clients", ServerService.wsClientsCount)
                .put("mode", DisplayController.state.mode).put("display", DisplayController.state.displayId)
                .put("autostart", if (Cfg.autostart) "user" else "off"))
            p == "/api/admin/hotspot" -> Http.json(r, JSONObject().put("state", "").put("supported", false))
            p == "/api/guest/list" -> Http.json(r, JSONObject().put("sessions", org.json.JSONArray()))
            p == "/api/guest/files" -> Http.json(r, JSONObject().put("files", org.json.JSONArray()).put("open", false))
            p.startsWith("/files/") -> serveFile(r, p.substring(7))
            else -> Http.err(r, 404, "not found")
        }
    }

    private fun state(r: Req) {
        val local = r.isLocal
        val c = cid(r)
        val viewer = if (local) Store.HOST_CID else c
        if (!local && c.isNotEmpty()) {
            val d = Store.touchDevice(c, r.ip, r.q("dname"), r.q("dtype"))
            val sg = r.q("sgen", "1").toIntOrNull() ?: 1
            if (sg < d.sessionGen) return Http.json(r, JSONObject().put("kicked", true).put("session_gen", d.sessionGen))
        }
        val ep = r.q("ep", "-1").toIntOrNull() ?: -1
        val last = r.q("msg", "0").toIntOrNull() ?: 0
        val reset = ep != Store.epoch
        val devs = Store.devicesJson()
        val dsig = Util.md5(devs.toString()).take(12)
        val files = Store.filesJson(viewer, local)
        val fsig = Util.md5(files.toString()).take(12)
        Http.json(r, JSONObject()
            .put("epoch", Store.epoch).put("reset", reset)
            .put("msgs", Store.msgsJson(viewer, local, if (reset) 0 else last))
            .put("ssid", Util.ssid(ctx))
            .put("dsig", dsig).put("devices", if (dsig != r.q("dsig")) devs else JSONObject.NULL)
            .put("fsig", fsig).put("files", if (fsig != r.q("fsig")) files else JSONObject.NULL)
            .put("settings", Store.publicSettings()))
    }

    private fun serveThumb(r: Req) {
        val name = r.q("name")
        val f = Store.safeFile(name)
        if (f == null || !f.isFile || !Store.canSee(f.name, cid(r), r.isLocal)) {
            return Http.err(r, 404, "not found")
        }
        val b = Store.thumbnailBytes(ctx, f) ?: return Http.err(r, 404, "no thumb")
        Http.bytes(r, 200, b, "image/jpeg", mapOf("Cache-Control" to "private, max-age=300"))
    }

    private fun serveAppIcon(r: Req) {
        val pkg = r.q("pkg").trim()
        val b = Store.appIconBytes(ctx, pkg) ?: return Http.err(r, 404, "no icon")
        Http.bytes(r, 200, b, "image/png", mapOf("Cache-Control" to "private, max-age=3600"))
    }

    private fun buildFinderHtml(): String {
        val ipsArr = org.json.JSONArray()
        for (ip in Util.ips()) ipsArr.put(ip)
        if (ipsArr.length() == 0) ipsArr.put(Util.ip())
        val seedObj = JSONObject()
            .put("name", Cfg.name)
            .put("cid", Cfg.cid)
            .put("ip", Util.ip())
            .put("port", Cfg.activePort)
            .put("mdns", Cfg.mdnsHost())
            .put("ips", ipsArr)
        return """<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>باحث LocalDrop TV — ${Cfg.name}</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;background:#07111b;color:#ecf3fa;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:18px;min-height:100vh;display:flex;flex-direction:column;align-items:center}
  .wrap{width:100%;max-width:520px;display:flex;flex-direction:column;gap:14px}
  .card{background:#0f1d2b;border:1px solid #26415c;border-radius:16px;padding:16px;display:flex;flex-direction:column;gap:10px}
  h1{margin:0;font-size:19px;color:#38bdf8}
  .muted{color:#94aabc;font-size:12.5px;line-height:1.5}
  .row{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
  input{flex:1;min-width:130px;background:#091522;color:#ecf3fa;border:1px solid #26415c;border-radius:10px;padding:10px 12px;font-size:14px;direction:ltr}
  button,.go{background:#0ea5e9;color:#fff;border:0;border-radius:10px;padding:10px 14px;font-weight:700;font-size:13.5px;cursor:pointer;text-decoration:none;display:inline-flex;align-items:center;justify-content:center;gap:6px}
  button.sec{background:#182b3e;border:1px solid #26415c}
  .hit{background:rgba(14,165,233,.12);border:1px solid #38bdf8;border-radius:12px;padding:12px;display:flex;align-items:center;justify-content:space-between;gap:10px}
  .hit.target{background:rgba(34,197,94,.12);border-color:#22c55e}
  .pill{font-size:11px;padding:3px 8px;border-radius:999px;background:#182b3e;color:#38bdf8;font-weight:700}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>🔍 الباحث الذكي عن LocalDrop TV</h1>
    <div class="muted">ملف مستقل يعمل من الهاتف أو الحاسوب دون إنترنت للعثور على جهاز <b>${Cfg.name}</b> تلقائياً حتى لو تغير عنوان الـ IP على الشبكة.</div>
    <div class="row">
      <input id="subInp" placeholder="شبكة فرعية مثال: 192.168.100">
      <input id="portInp" type="number" value="${Cfg.activePort}" style="max-width:95px">
    </div>
    <div class="row">
      <button onclick="startScan(true)" style="flex:1">🔍 بحث تلقائي في الشبكة الآن</button>
      <label class="muted" style="display:flex;align-items:center;gap:5px;cursor:pointer"><input id="autoOpen" type="checkbox" checked> فتح تلقائي عند الإيجاد</label>
    </div>
    <div class="muted" id="stat">جاهز للفحص...</div>
  </div>
  <div id="results" style="display:flex;flex-direction:column;gap:8px"></div>
</div>
<script>
const SEED = $seedObj;
const store = { get:k=>{try{return localStorage.getItem(k)}catch(e){return null}}, set:(k,v)=>{try{localStorage.setItem(k,v)}catch(e){}} };
let scanning = false, hits = new Map();
function addHit(url, info, isExact){
  if(hits.has(url)) return;
  hits.set(url, {url, info, isExact});
  renderHits();
  store.set('ld_finder_last', url);
  if(isExact && document.getElementById('autoOpen').checked && !window.__redirected){
    window.__redirected = true;
    document.getElementById('stat').textContent = '✅ تم العثور على ' + (info.name||'الجهاز') + ' على ' + url + ' — جارٍ الفتح...';
    setTimeout(()=>{ location.href = url; }, 450);
  }
}
function renderHits(){
  const box = document.getElementById('results');
  const arr = [...hits.values()].sort((a,b)=>(b.isExact?1:0)-(a.isExact?1:0));
  box.innerHTML = arr.map(h=>'<div class="hit '+(h.isExact?'target':'')+'"><div><div style="font-weight:800">'+(h.info.name||'LocalDrop TV')+(h.isExact?' ✓':'')+'</div><div class="muted" style="direction:ltr">'+h.url+' · '+(h.info.mode||'phone').toUpperCase()+' D'+(h.info.display??0)+'</div></div><a class="go" href="'+h.url+'">فتح التحكم</a></div>').join('');
}
async function probe(host, port, ms){
  const c = new AbortController(); const t = setTimeout(()=>c.abort(), ms||850);
  try{
    const r = await fetch('http://'+host+':'+port+'/api/ping', {mode:'cors', cache:'no-store', signal:c.signal});
    if(!r.ok) return null;
    const j = await r.json();
    if(j && j.app === 'localdrop') return j;
  }catch(e){} finally { clearTimeout(t); }
  return null;
}
function webrtcSubnets(){
  return new Promise(res=>{
    const subs = new Set();
    try{
      const PC = window.RTCPeerConnection || window.webkitRTCPeerConnection;
      if(!PC){ res([]); return; }
      const pc = new PC({iceServers:[]});
      pc.createDataChannel('d');
      pc.onicecandidate = e=>{
        if(!e || !e.candidate || !e.candidate.candidate){ try{pc.close()}catch(x){} res([...subs]); return; }
        const m = /(\d+\.\d+\.\d+)\.\d+/.exec(e.candidate.candidate);
        if(m && !m[1].startsWith('127.')) subs.add(m[1]);
      };
      pc.createOffer().then(o=>pc.setLocalDescription(o)).catch(()=>res([]));
      setTimeout(()=>{ try{pc.close()}catch(x){} res([...subs]); }, 900);
    }catch(e){ res([]); }
  });
}
async function startScan(manual){
  if(scanning) return; scanning = true; hits.clear(); renderHits(); window.__redirected = false;
  const stat = document.getElementById('stat');
  const wantPort = parseInt(document.getElementById('portInp').value, 10) || SEED.port || 8765;
  const ports = [wantPort].concat([8765,8766,8767,8768].filter(p=>p!==wantPort));
  stat.textContent = '⏳ فحص سريع للعناوين المعروفة و mDNS...';

  const quick = []; const seen = new Set();
  const addQ = (h,p)=>{ const k=h+':'+p; if(h&&!seen.has(k)){ seen.add(k); quick.push([h,p]); } };
  const lastSaved = store.get('ld_finder_last');
  if(lastSaved){ try{ const u=new URL(lastSaved); addQ(u.hostname, parseInt(u.port,10)||wantPort); }catch(e){} }
  if(SEED.mdns) ports.forEach(p=>addQ(SEED.mdns, p));
  (SEED.ips||[]).forEach(ip=>ports.forEach(p=>addQ(ip, p)));
  addQ(SEED.ip, wantPort);
  ['192.168.43.1','192.168.137.1'].forEach(ip=>ports.forEach(p=>addQ(ip, p)));

  await Promise.all(quick.map(async([h,p])=>{
    const j = await probe(h, p, 1200);
    if(j) addHit('http://'+h+':'+p+'/', j, j.cid===SEED.cid || j.name===SEED.name);
  }));

  if(hits.size === 0 || manual){
    const subSet = new Set();
    const userSub = (document.getElementById('subInp').value||'').trim().replace(/\.$/,'');
    if(userSub) subSet.add(userSub);
    (await webrtcSubnets()).forEach(s=>subSet.add(s));
    (SEED.ips||[]).forEach(ip=>{ const m=/^(\d+\.\d+\.\d+)\.\d+$/.exec(ip||''); if(m) subSet.add(m[1]); });
    ['192.168.100','192.168.1','192.168.0','192.168.43'].forEach(s=>subSet.add(s));
    const list = [];
    subSet.forEach(sn=>{ for(let i=1;i<255;i++) list.push(sn+'.'+i); });
    if(!document.getElementById('subInp').value && subSet.size) document.getElementById('subInp').value = [...subSet][0];
    let idx = 0;
    stat.textContent = '⏳ جارٍ مسح ' + list.length + ' عنوان في الشبكة على المنفذ ' + wantPort + '...';
    const worker = async()=>{
      while(idx < list.length && (!hits.size || !document.getElementById('autoOpen').checked)){
        const h = list[idx++];
        const j = await probe(h, wantPort, 650);
        if(j) addHit('http://'+h+':'+wantPort+'/', j, j.cid===SEED.cid || j.name===SEED.name);
      }
    };
    await Promise.all(Array.from({length:48}, worker));
  }
  scanning = false;
  stat.textContent = hits.size ? ('✓ تم العثور على ' + hits.size + ' جهاز') : 'لم يتم العثور على السيرفر — تأكد أن الهاتفين على نفس الشبكة وأن التطبيق مفتوح، أو اكتب بداية الـ IP مثل 192.168.1 ثم أعد البحث.';
}
startScan(false);
</script>
</body>
</html>"""
    }

    private fun preview(r: Req) {
        val f = Store.safeFile(r.q("name"))
        if (f == null || !f.isFile || !Store.canSee(f.name, cid(r), r.isLocal) || !Store.canTextPreview(f)) {
            return Http.err(r, 404, "not found")
        }
        val raw = FileInputStream(f).use { s ->
            val b = ByteArray(65536)
            var n = 0
            while (n < b.size) {
                val k = s.read(b, n, b.size - n)
                if (k < 0) break
                n += k
            }
            b.copyOf(n)
        }
        var text = String(raw, Charsets.UTF_8)
        if (f.length() > 65536) text += "\n\n... (64KB)"
        Http.json(r, JSONObject().put("name", f.name).put("text", text))
    }

    private fun serveFile(r: Req, name: String) {
        val f = Store.safeFile(name)
        if (f == null || !f.isFile || !Store.canSee(f.name, cid(r), r.isLocal)) return Http.err(r, 404, "not found")
        val size = f.length()
        var start = 0L
        var end = size - 1
        var code = 200
        val range = r.h("range")
        if (range.startsWith("bytes=") && size > 0) {
            val spec = range.substring(6).split(",")[0].trim()
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: 0
                start = (size - n).coerceAtLeast(0)
            } else {
                start = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) end = (b.toLongOrNull() ?: end).coerceAtMost(size - 1)
            }
            if (start > end || start >= size) {
                Http.head(r, 416, null, 0, mapOf("Content-Range" to "bytes */$size"))
                return
            }
            code = 206
        }
        val len = if (size == 0L) 0L else end - start + 1
        val extra = LinkedHashMap<String, String>()
        extra["Accept-Ranges"] = "bytes"
        if (code == 206) extra["Content-Range"] = "bytes $start-$end/$size"
        val enc = URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")
        val disp = if (r.query.containsKey("dl") || r.query.containsKey("download")) "attachment" else "inline"
        extra["Content-Disposition"] = "$disp; filename*=UTF-8''$enc"
        Http.head(r, code, Store.mime(f.name), len, extra)
        if (r.method == "HEAD") return
        if (start == 0L) Store.countDownload(f.name)
        FileInputStream(f).use { s ->
            var skip = start
            while (skip > 0) {
                val k = s.skip(skip)
                if (k <= 0) break
                skip -= k
            }
            val buf = ByteArray(256 * 1024)
            var left = len
            while (left > 0) {
                val k = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (k < 0) break
                r.out.write(buf, 0, k)
                left -= k
            }
        }
        r.out.flush()
    }

    // ================================================================== POST / DELETE
    private fun post(r: Req) {
        val p = r.path
        if (p == "/api/auth/login") {
            if (r.h("x-jisr") != "1") return Http.err(r, 403, "forbidden")
            val pw = r.json().optString("password", "")
            val real = Cfg.password
            return if (real.isEmpty() || pw == real) Http.json(r, JSONObject().put("ok", true).put("token", Cfg.authToken()))
            else Http.json(r, JSONObject().put("ok", false).put("error", "wrong_password"), 401)
        }
        if (r.h("x-jisr") != "1") return Http.err(r, 403, "forbidden")
        if (!authorized(r)) return Http.json(r, JSONObject().put("error", "auth_required").put("auth_required", true), 401)
        val me = if (r.isLocal) Store.HOST_CID else cid(r)
        when (p) {
            "/api/upload" -> upload(r, me)
            "/api/message" -> {
                val d = r.json()
                val text = d.optString("text", "").take(20000)
                if (text.isBlank()) return Http.err(r, 400, "empty")
                val reply = if (d.has("reply_to_id") && !d.isNull("reply_to_id")) d.optInt("reply_to_id") else null
                var file = if (d.has("file_name") && !d.isNull("file_name")) Store.cleanName(d.optString("file_name")) else ""
                if (file.isNotEmpty() && Store.safeFile(file)?.isFile != true) file = ""
                val m = Store.addMsg(me, d.optString("recipient_cid", "all").take(48), text, reply, file)
                if (!r.isLocal) {
                    val who = senderName(r, me)
                    Db.addText(text, who, r.ip)
                    Notify.received(ctx, ctx.getString(R.string.notif_text_from, who), text.take(300))
                }
                Http.json(r, JSONObject().put("ok", true).put("message", m).put("msg", m))
            }
            "/api/clipboard" -> {
                val d = r.json()
                val t = d.optString("text", "").take(100000)
                if (t.isEmpty()) return Http.err(r, 400, "empty")
                setClipboard(t)
                Store.addClip(me, t)
                if (d.optBoolean("paste_now", false) && Store.canRemote(me, r.isLocal)) {
                    // paste by typing: works in every text field, even without a clipboard menu
                    Input.handle(JSONObject().put("action", "text").put("text", t.take(500)))
                }
                Http.json(r, JSONObject().put("ok", true))
            }
            "/api/remote/input", "/api/studio/command" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                val act = d.optString("action", "")
                val cidSeq = d.optLong("_cid", 0L)
                val tid = BlackBox.beginTrace("http", r.ip, act, BlackBox.summarizeCommand(d), cidSeq)
                val res = CommandRouter.onCommand(ctx, act, d, tid)
                val outObj = res.payload.put("error", res.payload.optString("err", "")).put("tid", tid)
                if (cidSeq > 0L) outObj.put("_cid", cidSeq)
                BlackBox.setTraceAck(tid, "http ok=${res.ok}")
                Http.json(r, outObj)
            }
            "/api/remote/launch" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                val cidSeq = d.optLong("_cid", 0L)
                val tid = BlackBox.beginTrace("http", r.ip, "open_app", BlackBox.summarizeCommand(d), cidSeq)
                val res = CommandRouter.onCommand(ctx, "open_app", d, tid)
                val outObj = res.payload.put("error", res.payload.optString("err", "")).put("tid", tid)
                BlackBox.setTraceAck(tid, "launch ok=${res.ok}")
                Http.json(r, outObj)
            }
            "/api/studio/db/queue" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                val act = d.optString("action", "").trim()
                if (act.isEmpty()) return Http.err(r, 400, "missing_action")
                val rowId = StudioDb.enqueueCommand(act, d)
                Http.json(r, JSONObject().put("ok", true).put("id", rowId).put("seq", StudioDb.seq))
            }
            "/api/studio/db/config" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                StudioDb.setConfigBulk(d)
                Http.json(r, JSONObject().put("ok", true).put("seq", StudioDb.seq).put("config", StudioDb.configJson()))
            }
            "/api/studio/db/folder" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                when (d.optString("op", "add")) {
                    "remove" -> StudioDb.removeFolder(d.optLong("id", -1L))
                    "toggle" -> StudioDb.toggleFolder(d.optLong("id", -1L), d.optBoolean("enabled", true))
                    "rescan" -> StudioDb.rescanAllFolders()
                    else -> StudioDb.addFolder(d.optString("kind", "photo"), d.optString("path", ""), d.optString("label", ""))
                }
                Http.json(r, JSONObject().put("ok", true).put("snapshot", StudioDb.snapshotJson()))
            }
            "/api/studio/db/item" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                when (d.optString("op", "add")) {
                    "toggle" -> StudioDb.setItemEnabled(d.optLong("id", -1L), d.optBoolean("enabled", true))
                    "delete" -> StudioDb.deletePlaylistItem(d.optLong("id", -1L))
                    "clear" -> StudioDb.clearPlaylist()
                    else -> StudioDb.addPlaylistItem(d.optString("kind", "photo"), d.optString("uri", ""), d.optString("title", ""))
                }
                Http.json(r, JSONObject().put("ok", true).put("snapshot", StudioDb.snapshotJson()))
            }
            "/api/studio/db/note" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                when (d.optString("op", "save")) {
                    "toggle" -> StudioDb.toggleNote(d.optLong("id", -1L), d.optBoolean("enabled", true))
                    "pin" -> StudioDb.pinNote(d.optLong("id", -1L), d.optBoolean("pinned", true))
                    "delete" -> StudioDb.deleteNote(d.optLong("id", -1L))
                    else -> StudioDb.addOrUpdateNote(
                        d.optLong("id", -1L),
                        d.optString("title", ""),
                        d.optString("body", ""),
                        d.optString("time_label", ""),
                        d.optString("kind", "note"),
                        d.optBoolean("pinned", false),
                    ) ?: return Http.err(r, 400, "empty_title")
                }
                StudioStageActivity.refreshBoardIfOpen()
                Http.json(r, JSONObject().put("ok", true).put("snapshot", StudioDb.snapshotJson()))
            }
            "/api/blackbox/clear" -> {
                BlackBox.clear()
                Http.json(r, JSONObject().put("ok", true))
            }
            "/api/blackbox/trace" -> {
                val d = r.json()
                Cfg.deepTrace = d.optBoolean("on", !Cfg.deepTrace)
                BlackBox.record("STATE", "BLACKBOX", "Deep trace toggled", "on" to Cfg.deepTrace, "by" to r.ip)
                Http.json(r, JSONObject().put("ok", true).put("deep_trace", Cfg.deepTrace))
            }
            "/api/blackbox/client" -> {
                BlackBox.recordWebClientBatch(r.json().optJSONArray("events"))
                Http.json(r, JSONObject().put("ok", true))
            }
            "/api/settings/adb" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                if (d.has("adb_host")) Cfg.adbHost = d.optString("adb_host", "127.0.0.1")
                if (d.has("adb_port")) Cfg.adbPort = d.optInt("adb_port", 5555)
                if (d.has("adb_auto")) Cfg.adbAutoConnect = d.optBoolean("adb_auto", true)
                if (d.has("auto_force_restart")) Cfg.autoForceRestart = d.optBoolean("auto_force_restart", true)
                var actionMsg = ""
                var actionOk = true
                when {
                    d.optBoolean("disconnect", false) -> {
                        AdbBridge.disconnect()
                        if (RootBridge.privMode == "adb") RootBridge.stop()
                        actionMsg = "Disconnected ADB"
                    }
                    d.optBoolean("connect", false) -> {
                        val (ok, msg) = AdbBridge.connect(Cfg.adbHost, Cfg.adbPort)
                        actionOk = ok
                        actionMsg = msg
                        if (ok) {
                            RootBridge.startViaAdbNow()
                            Screen.ensureStartedForActiveDisplay(ctx)
                        }
                    }
                    d.optBoolean("enable_acc", false) -> {
                        val res = AdbBridge.enableAccessibilityViaAdb()
                        actionOk = res.ok
                        actionMsg = if (res.ok) "Accessibility enabled via ADB" else res.err
                    }
                }
                ServerService.broadcastStatus()
                Http.json(r, advancedStatusJson().put("ok", actionOk).put("msg", actionMsg))
            }
            "/api/adb/exec" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                val id = d.optString("id", "")
                val found = if (id.isNotEmpty()) AdbBridge.listCustomCommands().firstOrNull { it.id == id } else null
                val mode = found?.mode ?: d.optString("mode", "adb")
                val cmd = found?.command ?: d.optString("cmd", "")
                val res = AdbBridge.executeAny(ctx, mode, cmd)
                BlackBox.record("I", "CMD_RUN", "Custom/ADB exec", "mode" to mode, "ok" to res.ok, "exit" to res.exitCode)
                ServerService.broadcastStatus()
                Http.json(r, res.toJson())
            }
            "/api/custom-cmds" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                when (d.optString("op", "save")) {
                    "delete" -> AdbBridge.deleteCustomCommand(d.optString("id", ""))
                    "reset" -> AdbBridge.resetDefaultCommands()
                    else -> AdbBridge.addOrUpdateCustomCommand(
                        d.optString("id", ""),
                        d.optString("name", ""),
                        d.optString("mode", "adb"),
                        d.optString("command", ""),
                    ) ?: return Http.err(r, 400, "invalid_command")
                }
                Http.json(r, JSONObject().put("ok", true).put("commands", AdbBridge.listCustomCommandsJson()))
            }
            "/api/self-heal/restart" -> {
                if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
                val d = r.json()
                val reopenUi = d.optBoolean("reopen_ui", false)
                Http.json(r, JSONObject().put("ok", true).put("restarting", true))
                thread(isDaemon = true, name = "manual-force-restart") {
                    try { Thread.sleep(200) } catch (_: Exception) {}
                    SelfHeal.forceRestartProcess(ctx, "browser_manual_force_restart", reopenUi = reopenUi, manual = true)
                }
            }
            "/api/devices/rename" -> {
                val d = r.json()
                val target = d.optString("cid", "").take(48)
                val name = d.optString("name", "").trim().take(36)
                if (target.isEmpty() || name.isEmpty()) return Http.err(r, 400, "invalid")
                if (!r.isLocal && target != me) return Http.err(r, 403, "forbidden")
                if (!Store.rename(target, name, d.optString("color", ""), d.optString("icon", "").take(8))) return Http.err(r, 404, "not found")
                Http.json(r, JSONObject().put("ok", true))
            }
            "/api/devices/remote" -> {
                if (!r.isLocal) return Http.err(r, 403, "host only")
                val d = r.json()
                Store.setRemote(d.optString("cid"), d.optBoolean("allow", true))
                Http.json(r, JSONObject().put("ok", true))
            }
            "/api/devices/kick" -> {
                if (!r.isLocal) return Http.err(r, 403, "host only")
                Store.kick(r.json().optString("cid"))
                Http.json(r, JSONObject().put("ok", true))
            }
            else -> {
                // admin / hotspot / guest links / settings of the Windows version: nothing to do here
                try {
                    if (r.contentLength in 1..(1 shl 20)) r.body()
                } catch (_: Exception) {
                }
                Http.json(r, JSONObject().put("ok", true))
            }
        }
    }

    private fun advancedStatusJson(): JSONObject = JSONObject()
        .put("adb_host", Cfg.adbHost)
        .put("adb_port", Cfg.adbPort)
        .put("adb_auto", Cfg.adbAutoConnect)
        .put("adb_connected", AdbBridge.connected)
        .put("adb_banner", AdbBridge.deviceBanner)
        .put("adb_err", AdbBridge.lastError)
        .put("adb_fingerprint", AdbBridge.fingerprintHint())
        .put("priv_mode", RootBridge.privMode)
        .put("priv_alive", RootBridge.alive)
        .put("uid", RootBridge.uid)
        .put("has_su", RootBridge.hasSuBinary())
        .put("input", InputService.inst != null)
        .put("set_display_id", RootBridge.supportsDisplayId)
        .put("auto_force_restart", Cfg.autoForceRestart)
        .put("heal_count", Cfg.healCount)
        .put("last_heal_reason", Cfg.lastHealReason)
        .put("http_fail_streak", SelfHeal.httpFailStreak)
        .put("commands", AdbBridge.listCustomCommandsJson())

    private fun upload(r: Req, me: String) {
        val lenHeader = r.h("content-length").trim()
        val total = lenHeader.toLongOrNull() ?: return Http.err(r, 411, "length required")
        val name = Store.cleanName(r.q("name", "file"))
        var rec = r.q("recipient", "host").take(48).ifEmpty { "host" }
        if (rec.startsWith("g:")) rec = "host"
        val tmp = File(Store.folder, ".%06x.part".format(Random.nextInt(0, 0xFFFFFF)))
        var ok = false
        var fin: File? = null
        try {
            FileOutputStream(tmp).use { o ->
                val buf = ByteArray(256 * 1024)
                var left = total
                while (left > 0) {
                    val k = r.ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (k < 0) throw java.io.EOFException("upload aborted")
                    o.write(buf, 0, k)
                    left -= k
                }
            }
            val f = Store.uniqueFile(name)
            if (!tmp.renameTo(f)) throw java.io.IOException("rename failed")
            Store.setMeta(f.name, me, rec)
            val who = senderName(r, me)
            Db.addFile(f, who, r.ip)
            if (!r.isLocal) Notify.received(ctx, ctx.getString(R.string.notif_file_from, who), f.name)
            fin = f
            ok = true
        } finally {
            if (!ok) tmp.delete()
        }
        Http.json(r, JSONObject().put("ok", true).put("name", fin!!.name))
    }

    private fun delete(r: Req) {
        if (r.h("x-jisr") != "1") return Http.err(r, 403, "forbidden")
        if (!authorized(r)) return Http.json(r, JSONObject().put("error", "auth_required").put("auth_required", true), 401)
        val me = if (r.isLocal) Store.HOST_CID else cid(r)
        when (r.path) {
            "/api/files" -> {
                val f = Store.safeFile(r.q("name"))
                if (f == null || !f.isFile) return Http.err(r, 404, "not found")
                if (!Store.canSee(f.name, me, r.isLocal)) return Http.err(r, 404, "not found")
                Http.json(r, JSONObject().put("ok", f.delete()))
            }
            "/api/message" -> {
                val ok = Store.deleteMsg(r.q("id").toIntOrNull() ?: -1, me, r.isLocal)
                Http.json(r, JSONObject().put("ok", ok), if (ok) 200 else 403)
            }
            else -> Http.err(r, 404, "not found")
        }
    }

    // ================================================================== clipboard
    private fun getClipboard(): String {
        var out = ""
        val l = CountDownLatch(1)
        main.post {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                out = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
            } catch (_: Exception) {
            }
            l.countDown()
        }
        l.await(1500, TimeUnit.MILLISECONDS)
        return out
    }

    private fun setClipboard(t: String) {
        main.post {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("LocalDrop", t))
            } catch (_: Exception) {
            }
        }
    }

    // ================================================================== remote control
    /**
     * Text messages:
     *   'm <dx> <dy>' relative motion
     *   'p <t>'       ping -> 'P <t>'
     *   '{...}'       JSON routed through CommandRouter (Touch/Mouse/Studio/Settings)
     */
    private fun remoteWs(r: Req) {
        if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
        if (!Ws.accept(r)) return
        val wl = Any()
        val client = WsClient(r.out, wl)
        wsClients.add(client)
        ServerService.wsClientsCount = wsClients.size
        BlackBox.bump("ws.connect")
        BlackBox.record("STATE", "WS", "Controller connected", "ip" to r.ip, "clients" to wsClients.size, "display" to DisplayController.state.displayId)
        ServerService.updateNotificationNow()

        // Immediately send active Display / Mode / Input state so HTML follows Server automatically
        try {
            val st = DisplayController.state
            val initMsg = st.toJson()
                .put("default_input", Cfg.defaultInputMode)
                .put("quality", Cfg.qualityName())
                .put("ip", Util.ip())
                .put("port", Cfg.activePort)
                .put("clients", wsClients.size)
                .put("root", RootBridge.alive)
                .put("priv_mode", RootBridge.privMode)
                .put("uid", RootBridge.uid)
                .put("adb_connected", AdbBridge.connected)
                .put("input", InputService.inst != null)
                .put("phone_text_scale", Cfg.phoneTextScale.toDouble())
                .put("dex_text_scale", Cfg.dexTextScale.toDouble())
                .put("set_display_id", RootBridge.supportsDisplayId)
                .put("capture_mode", Screen.mode)
                .put("screen", Screen.running)
                .put("error", Cfg.lastError)
            synchronized(wl) { Ws.send(r.out, initMsg.toString().toByteArray(Charsets.UTF_8), 1) }
        } catch (_: Exception) {
        }

        try {
            while (true) {
                val f = Ws.read(r.ins) ?: break
                when (f.op) {
                    0x8 -> break
                    0x9 -> synchronized(wl) { Ws.send(r.out, f.data, 0xA) }
                    0x1 -> {
                        val t = f.text
                        when {
                            t.startsWith("m ") -> {
                                val a = t.split(" ")
                                if (a.size >= 3) {
                                    val dx = a[1].toDoubleOrNull() ?: 0.0
                                    val dy = a[2].toDoubleOrNull() ?: 0.0
                                    val tid = BlackBox.beginTrace("ws", r.ip, "move", "dx=${a[1]} dy=${a[2]}")
                                    Input.moveRel(dx, dy, tid)
                                }
                            }
                            t.startsWith("p") -> synchronized(wl) { Ws.send(r.out, ("P" + t.substring(1).take(64)).toByteArray(), 1) }
                            t.startsWith("{") -> try {
                                val d = JSONObject(t)
                                val act = d.optString("action", "")
                                val cidSeq = d.optLong("_cid", 0L)
                                val tid = if (act == "get_status" || act == "ping") 0L
                                else BlackBox.beginTrace("ws", r.ip, act, BlackBox.summarizeCommand(d), cidSeq)
                                val res = CommandRouter.onCommand(ctx, act, d, tid)
                                if (act == "launch") {
                                    val err = res.payload.optString("err", "")
                                    val ack = if (res.ok) "L1" else "L0 $err"
                                    BlackBox.setTraceAck(tid, ack)
                                    synchronized(wl) { Ws.send(r.out, ack.toByteArray(), 1) }
                                } else if (act in setOf(
                                        "open_app", "open_gallery", "play_video", "show_overlay", "hide_overlay",
                                        "media_control", "get_status", "set_quality", "set_control_mode", "switch_display",
                                        "show_qr", "restart_server", "kiosk_start", "kiosk_stop", "kiosk_pause",
                                        "kiosk_resume", "kiosk_next", "kiosk_prev", "kiosk_play_item",
                                        "set_kiosk_config", "db_apply_settings", "rescan_folders",
                                        "show_board", "add_note", "toggle_note", "pin_note", "delete_note",
                                        "adb_connect", "adb_exec", "run_custom_cmd", "force_restart"
                                    )) {
                                    val outObj = res.payload.put("type", "ack").put("tid", tid)
                                    if (cidSeq > 0L) outObj.put("_cid", cidSeq)
                                    BlackBox.setTraceAck(tid, "ack ok=${res.ok}")
                                    synchronized(wl) { Ws.send(r.out, outObj.toString().toByteArray(Charsets.UTF_8), 1) }
                                } else if ((cidSeq > 0L || Cfg.deepTrace) && act !in setOf("move", "move_abs")) {
                                    val st = DisplayController.state
                                    val ackObj = JSONObject()
                                        .put("type", "cmd_ack")
                                        .put("_cid", cidSeq)
                                        .put("tid", tid)
                                        .put("action", act)
                                        .put("display", st.displayId)
                                        .put("mode", st.mode)
                                        .put("backend", Input.lastInjectionBackend)
                                    BlackBox.setTraceAck(tid, "cmd_ack(D${st.displayId})")
                                    synchronized(wl) { Ws.send(r.out, ackObj.toString().toByteArray(Charsets.UTF_8), 1) }
                                }
                            } catch (e: Exception) {
                                BlackBox.record("W", "WS_JSON", "Malformed WS command", "ip" to r.ip, "err" to e.message, "raw" to t.take(120))
                            }
                        }
                    }
                }
            }
        } finally {
            wsClients.remove(client)
            ServerService.wsClientsCount = wsClients.size
            BlackBox.bump("ws.disconnect")
            BlackBox.record("STATE", "WS", "Controller disconnected", "ip" to r.ip, "clients" to wsClients.size)
            if (wsClients.isEmpty()) Input.releaseAll()
            ServerService.updateNotificationNow()
        }
    }

    private class ScrState(var credits: Int = 2, var force: Boolean = true) {
        @Volatile var alive = true
        @Volatile var feed = false
    }

    /**
     * Remote screen over WebSocket, same binary format as the Windows server:
     *   u8 type=1, u16 w, u16 h, u16 rect_count, u8 flags, then per rect
     *   u16 x, u16 y, u16 w, u16 h, u32 jpeg_len (little-endian), then the JPEGs.
     * Here every frame is one full-screen rect. Phone -> server: 'a' drawn, 'k' full frame,
     * 'p <t>' ping, 'w <px>' width, 'c0'/'c1' cursor feed. Server -> phone: 'C x y shape'.
     */
    private fun screenWs(r: Req) {
        fun qi(k: String, d: Int, lo: Int, hi: Int) = (r.q(k).toIntOrNull() ?: d).coerceIn(lo, hi)
        val maxW = qi("w", 1280, 320, 3840)
        val qLo = qi("q", 60, 20, 90)
        val fps = qi("fps", 30, 5, 60)
        val qHi = maxOf(qLo, 82)
        val clientCur = r.q("cur") == "client"
        if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
        if (!Ws.accept(r)) return
        val wl = Any()
        fun send(b: ByteArray, op: Int) = synchronized(wl) { Ws.send(r.out, b, op) }
        if (!Screen.running) {
            val deadline = System.currentTimeMillis() + 2000L
            while (Screen.switching && !Screen.running && System.currentTimeMillis() < deadline) {
                Thread.sleep(60)
            }
            if (!Screen.running) {
                send("NOSCREEN".toByteArray(), 1)
                return
            }
        }
        Screen.requestWidth(maxW)
        val lock = ReentrantLock()
        val cond = lock.newCondition()
        val st = ScrState()
        st.feed = clientCur

        thread(isDaemon = true, name = "scr-reader") {
            try {
                while (st.alive) {
                    val f = Ws.read(r.ins) ?: break
                    if (f.op == 0x8) break
                    if (f.op == 0x9) {
                        send(f.data, 0xA)
                        continue
                    }
                    if (f.op != 0x1) continue
                    val t = f.text
                    when {
                        t == "a" -> lock.withLock { st.credits = minOf(2, st.credits + 1); cond.signalAll() }
                        t == "k" -> lock.withLock { st.force = true; cond.signalAll() }
                        t.startsWith("p") -> send(("P" + t.substring(1).take(64)).toByteArray(), 1)
                        t.startsWith("w ") -> {
                            val w = t.substring(2).trim().toIntOrNull()
                            if (w != null) {
                                Screen.requestWidth(w)
                                lock.withLock { st.force = true; cond.signalAll() }
                            }
                        }
                        t == "c0" -> st.feed = false
                        t == "c1" -> st.feed = true
                    }
                }
            } catch (_: Exception) {
            } finally {
                st.alive = false
                lock.withLock { cond.signalAll() }
            }
        }

        if (clientCur) {
            thread(isDaemon = true, name = "scr-cursor") {
                var last = -1
                try {
                    while (st.alive) {
                        val v = Input.curVer
                        if (st.feed && v != last) {
                            last = v
                            send("C ${(Input.cx * 10000).toInt()} ${(Input.cy * 10000).toInt()} 1".toByteArray(), 1)
                        }
                        Thread.sleep(15)
                    }
                } catch (_: Exception) {
                    st.alive = false
                }
            }
        }

        var lastSeq = -1
        var refined = true
        var lastChange = System.currentTimeMillis()
        var lastSent = 0L
        val interval = 1000L / fps
        try {
            while (st.alive) {
                var force = false
                lock.withLock {
                    while (st.alive && st.credits <= 0) cond.await(500, TimeUnit.MILLISECONDS)
                    force = st.force
                    st.force = false
                }
                if (!st.alive) break
                if (!Screen.running) {
                    val deadline = System.currentTimeMillis() + 2000L
                    while (Screen.switching && !Screen.running && System.currentTimeMillis() < deadline) {
                        Thread.sleep(60)
                    }
                    if (!Screen.running) {
                        send("NOSCREEN".toByteArray(), 1)
                        break
                    }
                }
                var q = qLo
                var flags = 0
                var frame: Screen.Frame? = if (force) Screen.current() ?: Screen.next(-1, 1000) else Screen.next(lastSeq, 300)
                val now = System.currentTimeMillis()
                if (frame != null && (force || frame.seq != lastSeq)) {
                    lastChange = now
                    refined = qLo >= qHi
                } else if (!refined && now - lastChange > 350) {
                    // the screen settled: one sharp frame
                    frame = Screen.current()
                    q = qHi
                    flags = 2
                    refined = true
                } else {
                    frame = null
                }
                if (frame == null) continue
                val gap = interval - (System.currentTimeMillis() - lastSent)
                if (gap > 0) Thread.sleep(gap)
                val jpg = Screen.jpeg(frame, q)
                val rw = frame.bmp.width
                val rh = frame.bmp.height
                val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                head.put(1.toByte()).putShort(rw.toShort()).putShort(rh.toShort()).putShort(1.toShort()).put(flags.toByte())
                head.putShort(0.toShort()).putShort(0.toShort()).putShort(rw.toShort()).putShort(rh.toShort()).putInt(jpg.size)
                val msg = ByteArray(20 + jpg.size)
                System.arraycopy(head.array(), 0, msg, 0, 20)
                System.arraycopy(jpg, 0, msg, 20, jpg.size)
                send(msg, 2)
                lastSent = System.currentTimeMillis()
                lastSeq = frame.seq
                lock.withLock { st.credits-- }
            }
        } catch (_: Exception) {
        } finally {
            st.alive = false
        }
    }

    /**
     * Native controller video: hardware H.264 (see H264Session for the format).
     * Phone -> server text: 'k' key frame, 'p <t>' ping, 'w <px>' width, 'b <bps>' bitrate,
     * 'c0'/'c1' cursor feed. Server -> phone text: 'C x y shape', 'P <t>', 'NOSCREEN'.
     */
    private fun h264Ws(r: Req) {
        val maxW = (r.q("w").toIntOrNull() ?: 1280).coerceIn(480, 1920)
        val bps = (r.q("b").toIntOrNull() ?: 6_000_000).coerceIn(1_000_000, 20_000_000)
        val fps = (r.q("fps").toIntOrNull() ?: 60).coerceIn(15, 60)
        if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
        if (!Ws.accept(r)) return
        try {
            r.sock.sendBufferSize = 128 * 1024
        } catch (_: Exception) {
        }
        val wl = Any()
        fun send(b: ByteArray, op: Int) = synchronized(wl) { Ws.send(r.out, b, op) }
        if (!Screen.running) {
            val deadline = System.currentTimeMillis() + 2000L
            while (Screen.switching && !Screen.running && System.currentTimeMillis() < deadline) {
                Thread.sleep(60)
            }
            if (!Screen.running) {
                send("NOSCREEN".toByteArray(), 1)
                return
            }
        }
        val session = H264Session({ send(it, 2) }, maxW, bps, fps)
        var feed = r.q("cur") == "client"
        thread(isDaemon = true, name = "h264-reader") {
            try {
                while (session.alive) {
                    val f = Ws.read(r.ins) ?: break
                    if (f.op == 0x8) break
                    if (f.op == 0x9) {
                        send(f.data, 0xA)
                        continue
                    }
                    if (f.op != 0x1) continue
                    val t = f.text
                    when {
                        t == "k" -> session.requestKey()
                        t.startsWith("p") -> send(("P" + t.substring(1).take(64)).toByteArray(), 1)
                        t.startsWith("w ") -> t.substring(2).trim().toIntOrNull()?.let { session.changeWidth(it) }
                        t.startsWith("b ") -> t.substring(2).trim().toIntOrNull()?.let { session.changeBitrate(it) }
                        t == "c0" -> feed = false
                        t == "c1" -> feed = true
                    }
                }
            } catch (_: Exception) {
            } finally {
                session.alive = false
            }
        }
        thread(isDaemon = true, name = "h264-cursor") {
            var last = -1
            try {
                while (session.alive) {
                    val v = Input.curVer
                    if (feed && v != last) {
                        last = v
                        send("C ${(Input.cx * 10000).toInt()} ${(Input.cy * 10000).toInt()} 1".toByteArray(), 1)
                    }
                    Thread.sleep(15)
                }
            } catch (_: Exception) {
                session.alive = false
            }
        }
        try {
            session.run()
        } catch (_: Exception) {
        } finally {
            session.alive = false
            if (!Screen.running) {
                try {
                    send("NOSCREEN".toByteArray(), 1)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Old fallback: endless MJPEG (multipart) stream. */
    private fun mjpeg(r: Req) {
        if (!Store.canRemote(cid(r), r.isLocal)) return Http.err(r, 403, "remote_disabled")
        if (!Screen.running) return Http.err(r, 503, "no screen")
        val q = (r.q("q").toIntOrNull() ?: 55).coerceIn(20, 90)
        val fps = (r.q("fps").toIntOrNull() ?: 15).coerceIn(2, 30)
        r.q("w").toIntOrNull()?.let { Screen.requestWidth(it) }
        Http.head(r, 200, "multipart/x-mixed-replace; boundary=frame", -1)
        r.sock.soTimeout = 0
        var last = -1
        var lastSent = 0L
        try {
            while (Screen.running) {
                val f = Screen.next(last, 2000) ?: Screen.current() ?: continue
                val gap = 1000L / fps - (System.currentTimeMillis() - lastSent)
                if (gap > 0) Thread.sleep(gap)
                val jpg = Screen.jpeg(f, q)
                r.out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray())
                r.out.write(jpg)
                r.out.write("\r\n".toByteArray())
                r.out.flush()
                last = f.seq
                lastSent = System.currentTimeMillis()
            }
        } catch (_: Exception) {
        }
    }
}
