import http from 'node:http';
import { execFile } from 'node:child_process';
import fs from 'node:fs';

const PORT = 9988;
const ADB = fs.existsSync('E:\\AndroidDev\\sdk\\platform-tools\\adb.exe')
  ? 'E:\\AndroidDev\\sdk\\platform-tools\\adb.exe'
  : 'adb';

const ALLOWED_KEYS = new Set([
  'KEYCODE_DPAD_UP',
  'KEYCODE_DPAD_DOWN',
  'KEYCODE_DPAD_LEFT',
  'KEYCODE_DPAD_RIGHT',
  'KEYCODE_DPAD_CENTER',
  'KEYCODE_BACK',
  'KEYCODE_HOME',
  'KEYCODE_MENU',
  'KEYCODE_MEDIA_PLAY_PAUSE',
  'KEYCODE_MEDIA_REWIND',
  'KEYCODE_MEDIA_FAST_FORWARD',
  'KEYCODE_VOLUME_UP',
  'KEYCODE_VOLUME_DOWN',
  'KEYCODE_VOLUME_MUTE'
]);

const HTML = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>PrismCine TV 遥控器</title>
<style>
  * { box-sizing: border-box; user-select: none; -webkit-user-select: none; }
  body {
    margin: 0;
    min-height: 100vh;
    display: flex;
    align-items: center;
    justify-content: center;
    background: radial-gradient(circle at 30% 20%, #1b2842 0%, #0b0f19 70%);
    font-family: -apple-system, BlinkMacSystemFont, "Microsoft YaHei UI", sans-serif;
    color: #f5f7fa;
  }
  .remote {
    width: 280px;
    padding: 20px 18px 22px;
    border-radius: 34px;
    background: linear-gradient(160deg, rgba(28,36,54,0.92), rgba(14,19,32,0.96));
    border: 1.5px solid rgba(125, 211, 252, 0.35);
    box-shadow: 0 24px 60px rgba(0,0,0,0.65), inset 0 1px 0 rgba(255,255,255,0.18);
  }
  .header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 18px;
    padding: 0 4px;
  }
  .brand { display: flex; align-items: center; gap: 8px; font-weight: 600; font-size: 14px; }
  .dot { width: 8px; height: 8px; border-radius: 50%; background: #34d399; box-shadow: 0 0 8px #34d399; }
  .badge { font-size: 11px; color: #7dd3fc; background: rgba(56,189,248,0.14); padding: 3px 9px; border-radius: 99px; }

  .dpad-ring {
    position: relative;
    width: 196px;
    height: 196px;
    margin: 0 auto 20px;
    border-radius: 50%;
    background: radial-gradient(circle, #182133 0%, #111725 100%);
    border: 1.5px solid rgba(255,255,255,0.14);
    box-shadow: inset 0 4px 16px rgba(0,0,0,0.45);
  }
  .btn {
    border: 1px solid rgba(255,255,255,0.16);
    background: rgba(30,41,59,0.85);
    color: #f5f7fa;
    cursor: pointer;
    display: flex;
    align-items: center;
    justify-content: center;
    transition: transform 0.08s ease, border-color 0.12s ease, background 0.12s ease, box-shadow 0.12s ease;
  }
  .btn:hover {
    border-color: #7dd3fc;
    background: rgba(45,62,88,0.95);
    box-shadow: 0 0 12px rgba(56,189,248,0.28);
  }
  .btn:active, .btn.active {
    transform: scale(0.93);
    background: #38bdf8;
    color: #0b1120;
    border-color: #ffffff;
  }
  .dpad-btn { position: absolute; border-radius: 99px; font-size: 16px; font-weight: 700; }
  .up    { top: 10px; left: 50%; transform: translateX(-50%); width: 58px; height: 46px; }
  .down  { bottom: 10px; left: 50%; transform: translateX(-50%); width: 58px; height: 46px; }
  .left  { left: 10px; top: 50%; transform: translateY(-50%); width: 46px; height: 58px; }
  .right { right: 10px; top: 50%; transform: translateY(-50%); width: 46px; height: 58px; }
  .up:active, .down:active { transform: translateX(-50%) scale(0.93); }
  .left:active, .right:active { transform: translateY(-50%) scale(0.93); }

  .ok {
    position: absolute;
    top: 50%; left: 50%;
    transform: translate(-50%, -50%);
    width: 68px; height: 68px;
    border-radius: 50%;
    font-size: 15px; font-weight: 700;
    color: #0b1120;
    background: linear-gradient(135deg, #bae6fd 0%, #38bdf8 100%);
    border: 2px solid rgba(255,255,255,0.85);
    box-shadow: 0 6px 20px rgba(56,189,248,0.4);
  }
  .ok:active { transform: translate(-50%, -50%) scale(0.92); }

  .row { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; margin-bottom: 12px; }
  .pill { height: 40px; border-radius: 14px; font-size: 13px; font-weight: 500; }
  .launch { width: 100%; height: 40px; border-radius: 14px; font-size: 13px; font-weight: 600; margin-bottom: 12px; }
  .status {
    text-align: center;
    font-size: 11px;
    color: #94a3b8;
    min-height: 16px;
    font-family: ui-monospace, Consolas, monospace;
  }
</style>
</head>
<body>
  <div class="remote">
    <div class="header">
      <div class="brand"><span class="dot"></span>PrismCine 遥控器</div>
      <div class="badge">ADB 实时</div>
    </div>

    <div class="dpad-ring">
      <button class="btn dpad-btn up" data-key="KEYCODE_DPAD_UP" data-label="上 ▲">▲</button>
      <button class="btn dpad-btn down" data-key="KEYCODE_DPAD_DOWN" data-label="下 ▼">▼</button>
      <button class="btn dpad-btn left" data-key="KEYCODE_DPAD_LEFT" data-label="左 ◀">◀</button>
      <button class="btn dpad-btn right" data-key="KEYCODE_DPAD_RIGHT" data-label="右 ▶">▶</button>
      <button class="btn ok" data-key="KEYCODE_DPAD_CENTER" data-label="确认 OK">OK</button>
    </div>

    <div class="row">
      <button class="btn pill" data-key="KEYCODE_BACK" data-label="返回 ↩">↩ 返回</button>
      <button class="btn pill" data-key="KEYCODE_HOME" data-label="主页 ⌂">⌂ 主页</button>
      <button class="btn pill" data-key="KEYCODE_MENU" data-label="菜单 ☰">☰ 菜单</button>
    </div>

    <div class="row">
      <button class="btn pill" data-key="KEYCODE_MEDIA_REWIND" data-label="快退 ⏪">⏪</button>
      <button class="btn pill" data-key="KEYCODE_MEDIA_PLAY_PAUSE" data-label="播放/暂停 ⏯">⏯</button>
      <button class="btn pill" data-key="KEYCODE_MEDIA_FAST_FORWARD" data-label="快进 ⏩">⏩</button>
    </div>

    <div class="row">
      <button class="btn pill" data-key="KEYCODE_VOLUME_DOWN" data-label="音量 -">🔉 -</button>
      <button class="btn pill" data-key="KEYCODE_VOLUME_MUTE" data-label="静音">🔇</button>
      <button class="btn pill" data-key="KEYCODE_VOLUME_UP" data-label="音量 +">🔊 +</button>
    </div>

    <button class="btn launch" id="launchBtn">▶ 唤起 PrismCine</button>
    <div class="status" id="status">键盘也可用：方向键 / 回车 / Esc</div>
  </div>

<script>
  const statusEl = document.getElementById('status');
  function sendKey(key, label) {
    statusEl.textContent = '已发送：' + label;
    fetch('/key?code=' + encodeURIComponent(key)).catch(() => {
      statusEl.textContent = '发送失败，请检查模拟器';
    });
  }
  document.querySelectorAll('[data-key]').forEach(btn => {
    btn.addEventListener('click', () => sendKey(btn.dataset.key, btn.dataset.label));
  });
  document.getElementById('launchBtn').addEventListener('click', () => {
    statusEl.textContent = '正在唤起 PrismCine...';
    fetch('/launch').then(() => statusEl.textContent = '已唤起 PrismCine');
  });
  const keyMap = {
    ArrowUp: ['KEYCODE_DPAD_UP', '上 ▲'],
    ArrowDown: ['KEYCODE_DPAD_DOWN', '下 ▼'],
    ArrowLeft: ['KEYCODE_DPAD_LEFT', '左 ◀'],
    ArrowRight: ['KEYCODE_DPAD_RIGHT', '右 ▶'],
    Enter: ['KEYCODE_DPAD_CENTER', '确认 OK'],
    ' ': ['KEYCODE_DPAD_CENTER', '确认 OK'],
    Escape: ['KEYCODE_BACK', '返回 ↩'],
    Backspace: ['KEYCODE_BACK', '返回 ↩'],
    h: ['KEYCODE_HOME', '主页 ⌂'],
    H: ['KEYCODE_HOME', '主页 ⌂']
  };
  window.addEventListener('keydown', (e) => {
    const mapped = keyMap[e.key];
    if (mapped) {
      e.preventDefault();
      sendKey(mapped[0], mapped[1]);
    }
  });
</script>
</body>
</html>`;

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);
  if (url.pathname === '/key') {
    const code = url.searchParams.get('code') || '';
    if (!ALLOWED_KEYS.has(code)) {
      res.writeHead(400);
      res.end('invalid key');
      return;
    }
    execFile(ADB, ['shell', 'input', 'keyevent', code], () => {});
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('ok');
    return;
  }
  if (url.pathname === '/launch') {
    execFile(ADB, ['shell', 'am', 'start', '-n', 'com.prismcine.app/com.cinedeck.app.MainActivity'], () => {});
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('ok');
    return;
  }
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
  res.end(HTML);
});

server.listen(PORT, '127.0.0.1', () => {
  console.log(`PrismCine TV Remote ready at http://127.0.0.1:${PORT}`);
});
