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
    data class PushWebDav(val url: String, val user: String, val pass: String) : RemoteCommand()
}

/**
 * 借鉴 FongMi/TV 的内置局域网手机遥控器 + 手机打字搜片服务（端口 9979）：
 * - 无需 Root，同一 Wi-Fi 下手机浏览器打开 http://<电视IP>:9979 即可打字搜片、切页面、控播放器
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

    private fun handle(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val reqLine = reader.readLine() ?: return
                val path = reqLine.split(" ").getOrNull(1) ?: "/"
                when {
                    path.startsWith("/api/search") -> {
                        val q = URLDecoder.decode(path.substringAfter("q=", "").substringBefore("&"), "UTF-8").trim()
                        if (q.isNotEmpty()) _commands.tryEmit(RemoteCommand.Search(q))
                        writeHttp(s, "text/plain; charset=utf-8", "已发送到电视搜索：$q")
                    }
                    path.startsWith("/api/nav") -> {
                        val tab = path.substringAfter("tab=", "Home").substringBefore("&")
                        _commands.tryEmit(RemoteCommand.Navigate(tab))
                        writeHttp(s, "text/plain; charset=utf-8", "ok")
                    }
                    path.startsWith("/api/player") -> {
                        val act = path.substringAfter("act=", "").substringBefore("&")
                        if (act.isNotEmpty()) _commands.tryEmit(RemoteCommand.PlayerAction(act))
                        writeHttp(s, "text/plain; charset=utf-8", "ok")
                    }
                    path.startsWith("/api/sub") -> {
                        val u = URLDecoder.decode(path.substringAfter("u=", "").substringBefore("&"), "UTF-8").trim()
                        if (u.isNotEmpty()) _commands.tryEmit(RemoteCommand.PushSubscription(u))
                        writeHttp(s, "text/plain; charset=utf-8", "已推送 TVBox 订阅源到电视，正在自动刷新...")
                    }
                    path.startsWith("/api/iptv") -> {
                        val u = URLDecoder.decode(path.substringAfter("u=", "").substringBefore("&"), "UTF-8").trim()
                        if (u.isNotEmpty()) _commands.tryEmit(RemoteCommand.PushIptv(u))
                        writeHttp(s, "text/plain; charset=utf-8", "已推送 IPTV 直播源到电视，正在自动更新...")
                    }
                    path.startsWith("/api/webdav") -> {
                        val qPart = path.substringAfter("?", "")
                        val params = qPart.split("&").mapNotNull { kv ->
                            val i = kv.indexOf('=')
                            if (i > 0) kv.substring(0, i) to URLDecoder.decode(kv.substring(i + 1), "UTF-8") else null
                        }.toMap()
                        val u = params["u"].orEmpty().trim()
                        val usr = params["user"].orEmpty().trim()
                        val pwd = params["pass"].orEmpty()
                        if (u.isNotEmpty()) _commands.tryEmit(RemoteCommand.PushWebDav(u, usr, pwd))
                        writeHttp(s, "text/plain; charset=utf-8", "已推送 4K 网盘/Alist 配置到电视，正在自动连接...")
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
          .card{max-width:420px;margin:0 auto 14px;padding:16px;border-radius:22px;background:#151c2c;border:1px solid rgba(125,211,252,.25)}
          h2{margin:0 0 12px;font-size:16px;display:flex;align-items:center;gap:8px}
          .dot{width:8px;height:8px;border-radius:50%;background:#34d399;display:inline-block}
          .row{display:flex;gap:8px;margin-bottom:10px}
          input{flex:1;height:42px;border-radius:99px;border:1px solid rgba(255,255,255,.2);background:#0d121f;color:#fff;padding:0 16px;font-size:14px}
          button{height:42px;border-radius:99px;border:1px solid rgba(255,255,255,.16);background:#1f293d;color:#f5f7fa;font-size:13px;padding:0 14px;cursor:pointer}
          button.primary{background:linear-gradient(135deg,#7dd3fc,#38bdf8);color:#0b1120;font-weight:700;border:none}
          .grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
          #tip{font-size:12px;color:#7dd3fc;min-height:18px;text-align:center}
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
          <div class="card">
            <h2>快捷页面切换</h2>
            <div class="grid">
              <button onclick="nav('Home')">首页</button>
              <button onclick="nav('Library')">片库</button>
              <button onclick="nav('Live')">直播</button>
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
              <button onclick="pushIptv()">推直播</button>
            </div>
          </div>
          <div class="card">
            <h2>推送 WebDAV / Alist 4K 网盘片库</h2>
            <div class="row">
              <input id="wdUrl" placeholder="Alist 或 WebDAV 地址 (http://192.168.x.x:5244)" />
            </div>
            <div class="row">
              <input id="wdUser" placeholder="用户名（公开免密可留空）" />
              <input id="wdPass" type="password" placeholder="密码（可留空）" />
              <button class="primary" onclick="pushWebDav()">连接 4K 库</button>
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
            function pushWebDav(){
              const u = document.getElementById('wdUrl').value.trim();
              const user = document.getElementById('wdUser').value.trim();
              const pass = document.getElementById('wdPass').value;
              if(!u) return;
              fetch('/api/webdav?u='+encodeURIComponent(u)+'&user='+encodeURIComponent(user)+'&pass='+encodeURIComponent(pass))
                .then(r=>r.text()).then(t=>tip.textContent=t);
            }
            function nav(t){ fetch('/api/nav?tab='+t).then(()=>tip.textContent='已切换页面：'+t); }
            function act(a){ fetch('/api/player?act='+a).then(()=>tip.textContent='已发送指令：'+a); }
          </script>
        </body>
        </html>
    """.trimIndent()
}
