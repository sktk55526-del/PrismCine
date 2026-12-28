package com.cinedeck.app.bridge

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.BufferedReader
import java.io.InputStreamReader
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

    private fun handle(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val reqLine = reader.readLine() ?: return
                val path = reqLine.split(" ").getOrNull(1) ?: "/"
                val params = parseQuery(path)
                when {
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
                        val url = params["url"].orEmpty().trim()
                        if (url.isEmpty()) {
                            writeHttp(s, "text/plain; charset=utf-8", "请先填写网盘服务器地址")
                        } else {
                            val name = params["name"].orEmpty().trim().ifBlank { url }
                            val proto = params["proto"].orEmpty().ifBlank { "alist" }
                            val user = params["user"].orEmpty().trim()
                            val pwd = params["pwd"].orEmpty()
                            val root = params["root"].orEmpty().trim().ifBlank { "/" }
                            val dirPwd = params["dirPwd"].orEmpty()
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
              fetch('/api/cloud?'+q.toString()).then(r=>r.text()).then(t=>tip.textContent=t);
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
