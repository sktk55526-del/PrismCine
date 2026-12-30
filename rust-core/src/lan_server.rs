use crate::models::CoreError;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Semaphore;
use tokio::time::{timeout, Duration};

const MAX_REQUEST_BYTES: usize = 16_384;
const MAX_CONCURRENT_CONNS: usize = 16;
const READ_TIMEOUT: Duration = Duration::from_secs(5);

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

enum ReadRequestOutcome {
    Ok(String),
    Oversized,
    ClosedOrTimeout,
}

/// Reads a bounded HTTP/1.1 request (headers + full `Content-Length` body) within `READ_TIMEOUT`,
/// rejecting oversized requests (`> MAX_REQUEST_BYTES`) and preventing split-packet truncation.
async fn read_http_request(stream: &mut TcpStream) -> ReadRequestOutcome {
    let mut buf = Vec::with_capacity(2048);
    let mut chunk = [0u8; 2048];
    let mut oversized = false;
    let read_res = timeout(READ_TIMEOUT, async {
        loop {
            let n = stream.read(&mut chunk).await?;
            if n == 0 {
                break;
            }
            if buf.len().saturating_add(n) > MAX_REQUEST_BYTES {
                oversized = true;
                break;
            }
            buf.extend_from_slice(&chunk[..n]);
            if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                let headers = String::from_utf8_lossy(&buf[..pos]);
                let content_length = headers
                    .lines()
                    .find_map(|line| {
                        let (name, val) = line.split_once(':')?;
                        if name.trim().eq_ignore_ascii_case("content-length") {
                            val.trim().parse::<usize>().ok()
                        } else {
                            None
                        }
                    })
                    .unwrap_or(0);
                let total_len = pos.saturating_add(4).saturating_add(content_length);
                if total_len > MAX_REQUEST_BYTES {
                    oversized = true;
                    break;
                }
                if buf.len() >= total_len {
                    break;
                }
            }
        }
        std::io::Result::Ok(())
    })
    .await;

    if oversized {
        return ReadRequestOutcome::Oversized;
    }
    if read_res.is_err() || buf.is_empty() {
        return ReadRequestOutcome::ClosedOrTimeout;
    }
    ReadRequestOutcome::Ok(String::from_utf8_lossy(&buf).into_owned())
}

/// Starts a lightweight LAN HTTP server so phones can scan the TV QR code and push a subscription URL.
pub async fn start_lan_push_server<F>(port: u16, on_push: Arc<F>) -> Result<u16, CoreError>
where
    F: Fn(String) -> Result<(), CoreError> + Send + Sync + 'static,
{
    let listener = TcpListener::bind(("0.0.0.0", port))
        .await
        .map_err(|e| CoreError::Network {
            msg: format!("bind LAN push server on port {port}: {e}"),
        })?;
    let actual_port = listener
        .local_addr()
        .map_err(|e| CoreError::Network {
            msg: format!("read LAN push server addr: {e}"),
        })?
        .port();

    let conn_sem = Arc::new(Semaphore::new(MAX_CONCURRENT_CONNS));
    tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                continue;
            };
            let Ok(permit) = conn_sem.clone().try_acquire_owned() else {
                tokio::spawn(async move {
                    let _ = timeout(
                        Duration::from_millis(500),
                        stream.write_all(b"HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 4\r\n\r\nBusy"),
                    )
                    .await;
                    let _ = stream.shutdown().await;
                });
                continue;
            };
            let cb = on_push.clone();
            tokio::spawn(async move {
                let _permit = permit;
                let req = match read_http_request(&mut stream).await {
                    ReadRequestOutcome::Ok(req) => req,
                    ReadRequestOutcome::Oversized => {
                        let _ = stream
                            .write_all(b"HTTP/1.1 413 Payload Too Large\r\nConnection: close\r\nContent-Length: 9\r\n\r\nToo Large")
                            .await;
                        let _ = stream.shutdown().await;
                        return;
                    }
                    ReadRequestOutcome::ClosedOrTimeout => return,
                };
                if req.starts_with("POST /push") {
                    if let Some((_, body)) = req.split_once("\r\n\r\n") {
                        let pushed_url = body.trim().to_string();
                        if pushed_url.starts_with("http://") || pushed_url.starts_with("https://") {
                            let cb_blocking = cb.clone();
                            let saved =
                                tokio::task::spawn_blocking(move || cb_blocking(pushed_url))
                                    .await
                                    .ok()
                                    .and_then(Result::ok)
                                    .is_some();
                            let resp = if saved {
                                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nOK"
                            } else {
                                "HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\nContent-Length: 11\r\n\r\nSave Failed"
                            };
                            let _ = stream.write_all(resp.as_bytes()).await;
                            return;
                        }
                    }
                    let resp = "HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 11\r\n\r\nInvalid URL";
                    let _ = stream.write_all(resp.as_bytes()).await;
                } else {
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\n\r\n{PUSH_PAGE_HTML}",
                        PUSH_PAGE_HTML.len()
                    );
                    let _ = stream.write_all(resp.as_bytes()).await;
                }
            });
        }
    });

    Ok(actual_port)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    #[tokio::test]
    async fn handles_split_packet_post_push_and_rejects_invalid_url() {
        let received = Arc::new(Mutex::new(Vec::<String>::new()));
        let rec_cb = received.clone();
        let port = start_lan_push_server(
            0,
            Arc::new(move |url: String| {
                rec_cb.lock().expect("lock").push(url);
                Ok(())
            }),
        )
        .await
        .expect("start server");

        // 1) Simulate browser splitting HTTP headers and POST body into two TCP packets
        let body = "https://example.com/tv-sub.json";
        let headers = format!(
            "POST /push HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: {}\r\n\r\n",
            body.len()
        );
        let mut s1 = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect");
        s1.write_all(headers.as_bytes()).await.expect("write hdr");
        s1.flush().await.expect("flush hdr");
        tokio::time::sleep(Duration::from_millis(25)).await;
        s1.write_all(body.as_bytes()).await.expect("write body");
        s1.flush().await.expect("flush body");

        let mut resp1 = String::new();
        s1.read_to_string(&mut resp1).await.expect("read resp");
        assert!(resp1.starts_with("HTTP/1.1 200 OK"), "resp1={resp1}");
        assert_eq!(received.lock().expect("lock").as_slice(), &[body]);

        // 2) Reject non-http URL with 400 Bad Request
        let bad = "ftp://bad.example/sub.json";
        let bad_req = format!(
            "POST /push HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: {}\r\n\r\n{bad}",
            bad.len()
        );
        let mut s2 = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect2");
        s2.write_all(bad_req.as_bytes()).await.expect("write bad");
        let mut resp2 = String::new();
        s2.read_to_string(&mut resp2).await.expect("read resp2");
        assert!(
            resp2.starts_with("HTTP/1.1 400 Bad Request"),
            "resp2={resp2}"
        );

        // 3) GET / returns the HTML page
        let mut s3 = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect3");
        s3.write_all(b"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")
            .await
            .expect("write get");
        let mut resp3 = String::new();
        s3.read_to_string(&mut resp3).await.expect("read resp3");
        assert!(resp3.starts_with("HTTP/1.1 200 OK"));
        assert!(resp3.contains("PrismCine 电视扫码推源"));

        // 4) Reject oversized >16KB payload with 413 without invoking callback
        let huge = format!(
            "https://example.com/{}",
            "a".repeat(MAX_REQUEST_BYTES + 128)
        );
        let huge_req = format!(
            "POST /push HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: {}\r\n\r\n{huge}",
            huge.len()
        );
        let mut s4 = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect4");
        let _ = s4.write_all(huge_req.as_bytes()).await;
        let mut resp4_buf = [0u8; 256];
        let n4 = s4.read(&mut resp4_buf).await.expect("read resp4");
        let resp4 = String::from_utf8_lossy(&resp4_buf[..n4]);
        assert!(
            resp4.starts_with("HTTP/1.1 413 Payload Too Large"),
            "resp4={resp4}"
        );
        assert_eq!(received.lock().expect("lock").len(), 1);

        // 5) Reject Content-Length = usize::MAX without integer overflow or wrap-around bypass
        let overflow_req = format!(
            "POST /push HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: {}\r\n\r\nhttps://evil.example/a.json",
            usize::MAX
        );
        let mut s5 = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect5");
        let _ = s5.write_all(overflow_req.as_bytes()).await;
        let mut resp5_buf = [0u8; 256];
        let n5 = s5.read(&mut resp5_buf).await.expect("read resp5");
        let resp5 = String::from_utf8_lossy(&resp5_buf[..n5]);
        assert!(
            resp5.starts_with("HTTP/1.1 413 Payload Too Large"),
            "resp5={resp5}"
        );
        assert_eq!(received.lock().expect("lock").len(), 1);
    }

    #[tokio::test]
    async fn returns_500_when_push_callback_fails() {
        let port = start_lan_push_server(
            0,
            Arc::new(|_url: String| {
                Err(CoreError::Storage {
                    msg: "disk full".to_string(),
                })
            }),
        )
        .await
        .expect("start failing server");

        let body = "https://example.com/sub.json";
        let req = format!(
            "POST /push HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        );
        let mut s = TcpStream::connect(("127.0.0.1", port))
            .await
            .expect("connect");
        s.write_all(req.as_bytes()).await.expect("write");
        let mut resp = String::new();
        s.read_to_string(&mut resp).await.expect("read");
        assert!(
            resp.starts_with("HTTP/1.1 500 Internal Server Error"),
            "resp={resp}"
        );
    }
}
