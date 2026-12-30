package com.cinedeck.app.bridge

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.concurrent.thread

sealed class RemoteCommand {
    data class Search(val keyword: String) : RemoteCommand()
    data class Navigate(val tabName: String) : RemoteCommand()
    data class PlayerAction(val action: String) : RemoteCommand() // toggle_pause, seek_fwd, seek_rew, next_ep, back
    data class PushSubscription(val url: String) : RemoteCommand()
    data class PushIptv(val url: String) : RemoteCommand()
    data class PushCloudMount(
        val name: String,
        val baseUrl: String,
        val protocolId: String,
        val username: String,
        val password: String,
        val rootPath: String,
        val dirPassword: String = ""
    ) : RemoteCommand()
    data class PushNetdiskCookie(val providerId: String, val cookie: String) : RemoteCommand()
}

/**
 * 内置局域网手机遥控器 + 手机打字搜片 + 扫码推网盘服务（端口 9979）：
 * - 无需 Root，同一 Wi-Fi 下手机浏览器打开 http://<电视IP>:9979 即可打字搜片、切页面、控播放器、一键推送 Alist/OpenList/WebDAV 网盘配置
 */
object LanRemoteServer {
    private const val TAG = "PrismLanRemote"
    const val PORT = 9979

    private val _commands = MutableSharedFlow<RemoteCommand>(extraBufferCapacity = 16)
    val commands = _commands.asSharedFlow()

    @Volatile
    private var started = false
    private val pool = Executors.newCachedThreadPool()

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            thread(name = "PrismLanRemoteServer", isDaemon = true) {
                runCatching {
                    val server = ServerSocket(PORT)
                    Log.i(TAG, "LAN mobile remote listening on :$PORT")
                    while (true) {
                        val client = server.accept()
                        pool.execute { handle(client) }
                    }
                }.onFailure {
                    Log.w(TAG, "Failed to start LAN remote: ${it.message}")
                    started = false
                }
            }
        }
    }

    private fun parseQuery(path: String): Map<String, String> {
        val qs = path.substringAfter('?', "")
        if (qs.isBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        qs.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = pair.substring(0, idx)
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }
                    .getOrDefault(pair.substring(idx + 1))
                out[k] = v
            }
        }
        return out
    }

    /** Read exact HTTP headers + Content-Length body in BYTES (prevents UTF-8 multibyte hang when using CharArray). */
    private fun readHttpRequest(input: InputStream): Pair<String, String>? {
        val headerBuf = ByteArrayOutputStream(1024)
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (headerBuf.size() < 16_384) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                break
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        val headerText = headerBuf.toString("UTF-8")
        if (headerText.isBlank()) return null

        var contentLength = 0
        headerText.split("\r\n").forEach { line ->
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        val bodyStr = if (contentLength in 1..65_536) {
            val bodyBytes = ByteArray(contentLength)
            var totalRead = 0
            while (totalRead < contentLength) {
                val n = input.read(bodyBytes, totalRead, contentLength - totalRead)
                if (n <= 0) break
                totalRead += n
            }
            String(bodyBytes, 0, totalRead, Charsets.UTF_8)
        } else ""
        return headerText to bodyStr
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 5000
                val (headerText, bodyStr) = readHttpRequest(s.getInputStream()) ?: return
                val reqLine = headerText.substringBefore("\r\n")
                val reqParts = reqLine.split(" ")
                val path = reqParts.getOrNull(1) ?: "/"
                val params = parseQuery(path)
                when {
                    path.startsWith("/api/pan_cookie") -> {
                        val form = parseQuery("?$bodyStr").ifEmpty { params }
                        val prov = form["provider"].orEmpty().ifBlank { "quark" }
                        val cookie = form["cookie"].orEmpty().trim()
                        if (cookie.isEmpty()) {
                            writeHttp(s, "text/plain; charset=utf-8", "请先粘贴网盘 Cookie / Token")
                        } else {
                            _commands.tryEmit(RemoteCommand.PushNetdiskCookie(prov, cookie))
                            val label = NetdiskProvider.fromId(prov).label
                            writeHttp(s, "text/plain; charset=utf-8", "已推送 $label 凭证到电视，可直接秒播真 4K！")
                        }
                    }
                    path.startsWith("/api/search") -> {
                        val q = params["q"].orEmpty().trim()
                        if (q.isNotEmpty()) _commands.tryEmit(RemoteCommand.Search(q))
                        writeHttp(s, "text/plain; charset=utf-8", "已发送到电视搜索：$q")
                    }
                    path.startsWith("/api/nav") -> {
                        val tab = params["tab"].orEmpty().ifBlank { "Home" }
                        _commands.tryEmit(RemoteCommand.Navigate(tab))
                        writeHttp(s, "text/plain; charset=utf-8", "ok")
                    }
                    path.startsWith("/api/player") -> {
                        val act = params["act"].orEmpty()
                        if (act.isNotEmpty()) _commands.tryEmit(RemoteCommand.PlayerAction(act))
                        writeHttp(s, "text/plain; charset=utf-8", "ok")
                    }
                    path.startsWith("/api/sub") -> {
                        val u = params["u"].orEmpty().trim()
                        if (u.isNotEmpty()) _commands.tryEmit(RemoteCommand.PushSubscription(u))
                        writeHttp(s, "text/plain; charset=utf-8", "已推送 TVBox 订阅源到电视，正在自动刷新...")
                    }
                    path.startsWith("/api/iptv") -> {
                        val u = params["u"].orEmpty().trim()
                        if (u.isNotEmpty()) _commands.tryEmit(RemoteCommand.PushIptv(u))
                        writeHttp(s, "text/plain; charset=utf-8", "已推送 IPTV 直播源到电视，正在自动更新...")
                    }
                    path.startsWith("/api/cloud") -> {
                        val form = parseQuery("?$bodyStr").ifEmpty { params }
                        val url = form["url"].orEmpty().trim()
                        if (url.isEmpty()) {
                            writeHttp(s, "text/plain; charset=utf-8", "请先填写网盘服务器地址")
                        } else {
                            val name = form["name"].orEmpty().trim().ifBlank { url }
                            val proto = form["proto"].orEmpty().ifBlank { "alist" }
                            val user = form["user"].orEmpty().trim()
                            val pwd = form["pwd"].orEmpty()
                            val root = form["root"].orEmpty().trim().ifBlank { "/" }
                            val dirPwd = form["dirPwd"].orEmpty()
                            _commands.tryEmit(
                                RemoteCommand.PushCloudMount(
                                    name = name,
                                    baseUrl = url,
                                    protocolId = proto,
                                    username = user,
                                    password = pwd,
                                    rootPath = root,
                                    dirPassword = dirPwd
                                )
                            )
                            writeHttp(s, "text/plain; charset=utf-8", "已推送网盘「$name」到电视并自动加载！")
                        }
                    }
                    else -> writeHttp(s, "text/html; charset=utf-8", MOBILE_HTML)
                }
            }
        }
    }

    private fun writeHttp(socket: Socket, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private val MOBILE_HTML = """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
        <meta charset="UTF-8" />
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
        <title>PrismCine 手机无线遥控</title>
        <style>
          *{box-sizing:border-box}
          body{margin:0;padding:20px;background:#0b0f19;color:#f5f7fa;font-family:-apple-system,BlinkMacSystemFont,"Microsoft YaHei",sans-serif}
          .card{max-width:420px;margin:0 auto 14px;padding:16px;border-radius:22px;background:#151c2c;border:1px solid rgba(245,158,11,.28)}
          h2{margin:0 0 12px;font-size:16px;display:flex;align-items:center;gap:8px}
          .dot{width:8px;height:8px;border-radius:50%;background:#34d399;display:inline-block}
          .row{display:flex;gap:8px;margin-bottom:10px}
          input,select{flex:1;height:42px;border-radius:14px;border:1px solid rgba(255,255,255,.2);background:#0d121f;color:#fff;padding:0 14px;font-size:14px}
          button{height:42px;border-radius:14px;border:1px solid rgba(255,255,255,.16);background:#1f293d;color:#f5f7fa;font-size:13px;padding:0 14px;cursor:pointer}
          button.primary{background:linear-gradient(135deg,#fbbf24,#f59e0b);color:#0b1120;font-weight:700;border:none}
          .grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
          #tip{font-size:12px;color:#fbbf24;min-height:18px;text-align:center;margin-top:4px}
        </style>
        </head>
        <body>
          <div class="card">
            <h2><span class="dot"></span>PrismCine 手机搜片</h2>
            <div class="row">
              <input id="kw" placeholder="输入片名，一键发到电视搜索..." />
              <button class="primary" onclick="doSearch()">搜索</button>
            </div>
            <div id="tip"></div>
          </div>
          <div class="card" id="pan">
            <h2>推送五大网盘凭证到电视（真 4K 原画秒播）</h2>
            <div class="row">
              <select id="panProv" onchange="updatePanPlaceholder()">
                <option value="quark">夸克网盘 (pan.quark.cn · Cookie)</option>
                <option value="uc">UC 网盘 (drive.uc.cn · Cookie)</option>
                <option value="aliyun">阿里云盘 (alipan.com · 32位 Refresh Token)</option>
                <option value="115">115 网盘 (115.com · Cookie)</option>
                <option value="123">123 云盘 (123pan.com · 手机号:密码 或 Token)</option>
              </select>
            </div>
            <div class="row">
              <input id="panCookie" placeholder="粘贴夸克完整 Cookie（如 __pus=...; __puus=...）" />
            </div>
            <button class="primary" style="width:100%" onclick="pushPanCookie()">一键推送凭证到电视</button>
          </div>
          <div class="card" id="cloud">
            <h2>推送 4K 网盘到电视（Alist / OpenList / WebDAV）</h2>
            <div class="row">
              <select id="cProto">
                <option value="alist">Alist / OpenList</option>
                <option value="webdav">标准 WebDAV (NAS)</option>
              </select>
              <input id="cName" placeholder="名称（如：我家小雅）" />
            </div>
            <div class="row">
              <input id="cUrl" placeholder="服务器地址（如 http://192.168.1.10:5678）" />
            </div>
            <div class="row">
              <input id="cUser" placeholder="账号（公开站留空）" />
              <input id="cPwd" type="password" placeholder="密码 / Token" />
            </div>
            <div class="row">
              <input id="cRoot" placeholder="起始路径（默认 /）" value="/" />
              <input id="cDirPwd" type="password" placeholder="目录密码（可选）" />
            </div>
            <button class="primary" style="width:100%" onclick="pushCloud()">一键推送网盘到电视</button>
          </div>
          <div class="card">
            <h2>快捷页面切换</h2>
            <div class="grid">
              <button onclick="nav('Home')">首页</button>
              <button onclick="nav('Library')">片库</button>
              <button onclick="nav('Live')">直播</button>
              <button onclick="nav('Cloud')">网盘</button>
              <button onclick="nav('Search')">搜索</button>
              <button onclick="nav('History')">历史</button>
              <button onclick="nav('Settings')">设置</button>
            </div>
          </div>
          <div class="card">
            <h2>推送片源 & 直播源到电视</h2>
            <div class="row">
              <input id="subUrl" placeholder="粘贴 TVBox JSON 订阅链接..." />
              <button class="primary" onclick="pushSub()">推片源</button>
            </div>
            <div class="row">
              <input id="iptvUrl" placeholder="粘贴 IPTV 直播源 (.m3u / .txt)..." />
              <button class="primary" onclick="pushIptv()">推直播</button>
            </div>
          </div>
          <div class="card">
            <h2>播放器无线控制</h2>
            <div class="grid">
              <button onclick="act('seek_rew')">⏪ -10s</button>
              <button class="primary" onclick="act('toggle_pause')">⏯ 播放/暂停</button>
              <button onclick="act('seek_fwd')">⏩ +10s</button>
              <button onclick="act('next_ep')">⏭ 下一集</button>
              <button onclick="act('back')">↩ 返回</button>
            </div>
          </div>
          <script>
            const tip = document.getElementById('tip');
            function doSearch(){
              const v = document.getElementById('kw').value.trim();
              if(!v) return;
              fetch('/api/search?q='+encodeURIComponent(v)).then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function updatePanPlaceholder(){
              const p = document.getElementById('panProv').value;
              const inp = document.getElementById('panCookie');
              const map = {
                quark: '粘贴夸克完整 Cookie（如 __pus=...; __puus=...）',
                uc: '粘贴 UC 网盘完整 Cookie',
                aliyun: '粘贴阿里云盘 32 位 Refresh Token',
                '115': '粘贴 115 网盘 Cookie（含 UID=...; CID=...; SEID=...）',
                '123': '填「手机号:密码」或直接粘贴 Bearer Token'
              };
              inp.placeholder = map[p] || '粘贴网盘凭证';
            }
            function pushPanCookie(){
              const cookie = document.getElementById('panCookie').value.trim();
              if(!cookie){ tip.textContent='请先粘贴网盘 Cookie 或 Token'; return; }
              const prov = document.getElementById('panProv').value;
              fetch('/api/pan_cookie', {
                method: 'POST',
                headers: {'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'},
                body: 'provider='+encodeURIComponent(prov)+'&cookie='+encodeURIComponent(cookie)
              }).then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function pushCloud(){
              const url = document.getElementById('cUrl').value.trim();
              if(!url){ tip.textContent='请先填写服务器地址'; return; }
              const q = new URLSearchParams({
                proto: document.getElementById('cProto').value,
                name: document.getElementById('cName').value.trim(),
                url: url,
                user: document.getElementById('cUser').value.trim(),
                pwd: document.getElementById('cPwd').value,
                root: document.getElementById('cRoot').value.trim() || '/',
                dirPwd: document.getElementById('cDirPwd').value
              });
              fetch('/api/cloud', {
                method: 'POST',
                headers: {'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'},
                body: q.toString()
              }).then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function pushSub(){
              const v = document.getElementById('subUrl').value.trim();
              if(!v) return;
              fetch('/api/sub?u='+encodeURIComponent(v)).then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function pushIptv(){
              const v = document.getElementById('iptvUrl').value.trim();
              if(!v) return;
              fetch('/api/iptv?u='+encodeURIComponent(v)).then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function nav(t){ fetch('/api/nav?tab='+t).then(()=>tip.textContent='已切换页面：'+t); }
            function act(a){ fetch('/api/player?act='+a).then(()=>tip.textContent='已发送指令：'+a); }
          </script>
        </body>
        </html>
    """.trimIndent()
}
