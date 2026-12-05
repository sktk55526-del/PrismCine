use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

const PUSH_PAGE_HTML: &str = r#"<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>PrismCine 电视推源</title>
<style>
  body { margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
         background:radial-gradient(circle at 20% 20%, #2a3a52, #0c0e14 70%); color:#f5f7fa;
         font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif; padding:20px; }
  .card { width:100%; max-width:400px; padding:24px; border-radius:28px;
          background:rgba(28,32,42,0.55); backdrop-filter:blur(24px);
          border:1px solid rgba(255,255,255,0.2); box-shadow:inset 0 1px 0 rgba(255,255,255,0.3); }
  h1 { margin:0 0 8px; font-size:18px; font-weight:600; }
  p { margin:0 0 16px; font-size:13px; color:rgba(245,247,250,0.72); }
  input { width:100%; box-sizing:border-box; padding:12px 16px; border-radius:999px;
          border:1px solid rgba(255,255,255,0.2); background:rgba(255,255,255,0.08);
          color:#fff; font-size:14px; outline:none; margin-bottom:14px; }
  button { width:100%; padding:12px; border-radius:999px; border:none; font-size:14px;
           font-weight:600; background:#f5f7fa; color:#0c0e14; cursor:pointer; }
  #msg { margin-top:12px; font-size:12px; color:#34d399; min-height:18px; }
</style>
</head>
<body>
  <div class="card">
    <h1>PrismCine 电视扫码推源</h1>
    <p>粘贴你的 JSON 片源菜单地址，一键同步到电视。</p>
    <input id="u" type="url" placeholder="https://example.com/tv-config.json" />
    <button onclick="send()">推送到电视</button>
    <div id="msg"></div>
  </div>
  <script>
    async function send(){
      const url = document.getElementById('u').value.trim();
      if(!url) return;
      const r = await fetch('/push', { method:'POST', body: url });
      document.getElementById('msg').textContent = r.ok ? '已推送到电视，正在自动拉取片源' : '推送失败，请检查链接';
    }
  </script>
</body>
</html>"#;

/// Starts a lightweight LAN HTTP server so phones can scan TV QR code and push a subscription URL.
pub async fn start_lan_push_server<F>(port: u16, on_push: Arc<F>) -> Result<u16, String>
where
    F: Fn(String) + Send + Sync + 'static,
{
    let listener = TcpListener::bind(("0.0.0.0", port))
        .await
        .map_err(|e| e.to_string())?;
    let actual_port = listener.local_addr().map_err(|e| e.to_string())?.port();

    tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                continue;
            };
            let cb = on_push.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let Ok(n) = stream.read(&mut buf).await else {
                    return;
                };
                if n == 0 {
                    return;
                }
                let req = String::from_utf8_lossy(&buf[..n]);
                if req.starts_with("POST /push") {
                    if let Some((_, body)) = req.split_once("\r\n\r\n") {
                        let pushed_url = body.trim().to_string();
                        if pushed_url.starts_with("http://") || pushed_url.starts_with("https://") {
                            cb(pushed_url);
                            let resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK";
                            let _ = stream.write_all(resp.as_bytes()).await;
                            return;
                        }
                    }
                    let resp = "HTTP/1.1 400 Bad Request\r\nContent-Length: 11\r\n\r\nInvalid URL";
                    let _ = stream.write_all(resp.as_bytes()).await;
                } else {
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\n\r\n{}",
                        PUSH_PAGE_HTML.len(),
                        PUSH_PAGE_HTML
                    );
                    let _ = stream.write_all(resp.as_bytes()).await;
                }
            });
        }
    });

    Ok(actual_port)
}
