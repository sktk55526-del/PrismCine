#!/usr/bin/env python3
"""
PrismCine 片源画质体检 + 马甲去重 + 综合排序脚本
- 对 sources/cinedeck.json 里的全部片源并发执行真实体检：
  1. 校验接口可用性、分类干净度、响应延迟（2 轮测速）
  2. 抽样解析真实 M3U8 / MP4 播放流，探测真实分辨率（4K/2K/1080P/720P/SD）、视频码率、编码（H.265/H.264）、切片下载速度与疑似广告断点数量
  3. 基于片单指纹（vod_play_from 标识 + 最新片单重合度）自动识别换域名马甲镜像，每组只保留画质最高且最快的节点
  4. 按「画质优先 + 码率/编码加分 + 流畅度与延迟」综合排序，并给片源名称打上实测清晰度标签（如 [4K] / [1080P]）
- 写回 sources/cinedeck.json 与 android/app/src/main/assets/cinedeck.json
"""

import argparse
import concurrent.futures
import json
import os
import re
import shutil
import ssl
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

ROOT = Path(__file__).resolve().parent.parent
SOURCES_JSON = ROOT / "sources" / "cinedeck.json"
ASSETS_JSON = ROOT / "android" / "app" / "src" / "main" / "assets" / "cinedeck.json"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

NO_PROXY_OPENER = urllib.request.build_opener(
    urllib.request.ProxyHandler({}),
    urllib.request.HTTPSHandler(context=SSL_CTX),
)
DEF_OPENER = urllib.request.build_opener(
    urllib.request.HTTPSHandler(context=SSL_CTX),
)
HAS_PROXY_ENV = any("proxy" in k.lower() and v for k, v in os.environ.items())
NO_PROXY_ENV = {k: v for k, v in os.environ.items() if "proxy" not in k.lower()}

UA = "CineDeck/0.1 (Android; Rust)"
BROWSER_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36"
FFPROBE_BIN = shutil.which("ffprobe")

SPAM_RE = re.compile(
    r"(q群|加群|试玩|体验新4k|正式版本|公众号|联系微信|获取更多免费资源|请加群|"
    r"lsbzy|yutu|bhziyuan|探花|嫖娼|丝袜|人妻|熟女|无码|有码|里番|伦理|三级|淫妻|绿帽|网曝|麻豆|糖心|国产传媒|日韩无码|日韩有码|巨乳|乱伦|3P|\b[A-Z]{2,6}-\d{3,4}\b)",
    re.IGNORECASE,
)
MAINSTREAM_CAT_RE = re.compile(
    r"(电影|动作片|喜剧片|爱情片|科幻片|恐怖片|剧情片|战争片|连续剧|国产剧|港台剧|欧美剧|日韩剧|电视剧|综艺|纪录片)"
)
SKIP_SAMPLE_RE = re.compile(r"(预告|抢先|枪版|TC|TS|解说|花絮|PV|特辑|短剧|爽剧|女频|男频|微短剧)", re.IGNORECASE)
OLD_TAG_RE = re.compile(r"\s*\[(?:\d+ms|4K|2K|1080P|720P|SD|未知|HD|超清|蓝光)[^\]]*\]\s*", re.IGNORECASE)
GENERIC_PLAY_FROM = {
    "", "m3u8", "mp4", "hls", "ckplayer", "dplayer", "h5", "yun", "vip", "play",
    "zuidall", "default", "line1", "line2", "hd", "sd", "4k", "1080p",
}


@dataclass
class StreamQuality:
    width: int = 0
    height: int = 0
    bitrate_kbps: int = 0
    dl_kbps: int = 0
    codec: str = ""
    ad_breaks: int = 0
    stream_host: str = ""
    probed_url: str = ""

    @property
    def short_side(self) -> int:
        return min(self.width, self.height) if (self.width > 0 and self.height > 0) else 0

    @property
    def long_side(self) -> int:
        return max(self.width, self.height)

    @property
    def tier(self) -> str:
        s, l = self.short_side, self.long_side
        if s >= 2000 or l >= 3600:
            return "4K"
        if s >= 1350 or l >= 2400:
            return "2K"
        if s >= 980 or l >= 1800:
            return "1080P"
        if s >= 660 or l >= 1200:
            return "720P"
        if l > 0:
            return "SD"
        return "未知"

    @property
    def tier_score(self) -> int:
        return {
            "4K": 4000,
            "2K": 3000,
            "1080P": 2000,
            "720P": 1000,
            "SD": 300,
            "未知": 0,
        }[self.tier]


@dataclass
class ProbeResult:
    site: dict
    healthy: bool = False
    api_ms: int = 999_999
    is_web: bool = False
    quality: StreamQuality = field(default_factory=StreamQuality)
    play_froms: set[str] = field(default_factory=set)
    titles: set[str] = field(default_factory=set)
    score: float = -1e9
    mirror_group: str = ""


def http_get_bytes(url: str, timeout: int = 7, max_bytes: int = 800_000, headers: dict | None = None) -> tuple[bytes, float]:
    hdrs = {"User-Agent": UA, "Accept": "*/*"}
    if headers:
        hdrs.update(headers)
    safe_url = urllib.parse.quote(url, safe=":/?&=%#-_.+@~")
    openers = (NO_PROXY_OPENER, DEF_OPENER) if HAS_PROXY_ENV else (DEF_OPENER,)
    last_err: Exception | None = None
    for opener in openers:
        try:
            req = urllib.request.Request(safe_url, headers=hdrs)
            t0 = time.time()
            with opener.open(req, timeout=timeout) as resp:
                if resp.status not in (200, 206):
                    raise RuntimeError(f"HTTP {resp.status}")
                data = resp.read(max_bytes)
                elapsed = max(time.time() - t0, 0.001)
                return data, elapsed
        except Exception as e:
            last_err = e
    raise last_err or RuntimeError("HTTP request failed")


def root_domain(url: str) -> str:
    host = urllib.parse.urlparse(url).netloc.lower().split(":")[0]
    parts = [p for p in host.split(".") if p]
    if len(parts) >= 2:
        return ".".join(parts[-2:])
    return host


def normalize_title(t: str) -> str:
    return re.sub(r"[\s\-_·:：,，。!！?？()（）\[\]【】《》]+", "", t.strip().lower())


def extract_sample_streams(vod_list: list[dict], limit: int = 6) -> list[str]:
    """从片单里挑出最多 limit 条代表性的 .m3u8/.mp4 直链，跨所有 $$$ 播放线路采样并优先避开预告/枪版。"""
    preferred: list[str] = []
    fallback: list[str] = []
    seen_urls: set[str] = set()
    seen_cdns: set[str] = set()

    for item in vod_list[:18]:
        if not isinstance(item, dict):
            continue
        name = str(item.get("vod_name", ""))
        remarks = str(item.get("vod_remarks", ""))
        type_name = str(item.get("type_name", ""))
        play_url = str(item.get("vod_play_url", ""))
        if not play_url:
            continue
        if SPAM_RE.search(f"{name} {type_name}"):
            continue

        is_skip = bool(SKIP_SAMPLE_RE.search(f"{name} {remarks} {type_name}"))

        for group in play_url.split("$$$"):
            picked_in_group: str | None = None
            for ep in group.split("#"):
                u = ep.split("$", 1)[1].strip() if "$" in ep else ep.strip()
                if not u.startswith("http"):
                    continue
                low = u.lower()
                if ".m3u8" in low or ".mp4" in low:
                    picked_in_group = u
                    if ".m3u8" in low:
                        break
            if not picked_in_group or picked_in_group in seen_urls:
                continue
            cdn = root_domain(picked_in_group)
            seen_urls.add(picked_in_group)
            if not is_skip:
                # 优先收集不同 CDN 的多条线路，避免第 1 条线失效/720P 误杀整站
                if cdn not in seen_cdns or len(preferred) < limit:
                    seen_cdns.add(cdn)
                    preferred.append(picked_in_group)
            else:
                if len(fallback) < limit:
                    fallback.append(picked_in_group)
        if len(preferred) >= limit:
            break

    return (preferred + fallback)[:limit]


def strip_ts_fake_prefix(data: bytes) -> bytes:
    """部分资源站会在 TS 切片前伪装 PNG/GIF 头，定位真正的 MPEG-TS 0x47 同步包起点。"""
    if len(data) < 564:
        return data
    if data[0] == 0x47 and data[188] == 0x47 and data[376] == 0x47:
        return data
    limit = min(len(data) - 377, 4096)
    for i in range(limit):
        if data[i] == 0x47 and data[i + 188] == 0x47 and data[i + 376] == 0x47:
            return data[i:]
    return data


def ffprobe_bytes(data: bytes) -> tuple[int, int, str, int]:
    """用 ffprobe 解析内存中的切片字节，返回 (width, height, codec, bitrate_kbps)。"""
    if not FFPROBE_BIN or len(data) < 2048:
        return (0, 0, "", 0)
    cleaned = strip_ts_fake_prefix(data)
    cmd = [
        FFPROBE_BIN,
        "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "stream=width,height,codec_name,bit_rate",
        "-of", "json",
        "pipe:0",
    ]
    try:
        proc = subprocess.run(cmd, input=cleaned, capture_output=True, timeout=5)
        if proc.returncode != 0 or not proc.stdout:
            return (0, 0, "", 0)
        info = json.loads(proc.stdout.decode("utf-8", errors="ignore"))
        streams = info.get("streams") or []
        if not streams:
            return (0, 0, "", 0)
        st = streams[0]
        w = int(st.get("width") or 0)
        h = int(st.get("height") or 0)
        codec = str(st.get("codec_name") or "").lower()
        br = int(int(st.get("bit_rate") or 0) // 1000)
        return (w, h, codec, br)
    except Exception:
        return (0, 0, "", 0)


def ffprobe_url(url: str, referer: str = "") -> tuple[int, int, str, int]:
    """兜底：当切片被 AES-128 加密、MP4 moov 在尾部或 CDN 校验 Referer 时，让 ffprobe 直接探流。"""
    if not FFPROBE_BIN:
        return (0, 0, "", 0)
    safe_url = urllib.parse.quote(url, safe=":/?&=%#-_.+@~")
    cmd = [
        FFPROBE_BIN,
        "-v", "error",
        "-user_agent", BROWSER_UA,
    ]
    if referer:
        cmd.extend(["-headers", f"Referer: {referer}\r\n"])
    cmd.extend([
        "-rw_timeout", "6000000",
        "-select_streams", "v:0",
        "-show_entries", "stream=width,height,codec_name,bit_rate",
        "-of", "json",
        safe_url,
    ])
    envs = (NO_PROXY_ENV, os.environ) if HAS_PROXY_ENV else (os.environ,)
    for env in envs:
        try:
            proc = subprocess.run(cmd, capture_output=True, timeout=10, env=env)
            if proc.returncode != 0 or not proc.stdout:
                continue
            info = json.loads(proc.stdout.decode("utf-8", errors="ignore"))
            streams = info.get("streams") or []
            if not streams:
                continue
            st = streams[0]
            w = int(st.get("width") or 0)
            h = int(st.get("height") or 0)
            codec = str(st.get("codec_name") or "").lower()
            br = int(int(st.get("bit_rate") or 0) // 1000)
            if h > 0:
                return (w, h, codec, br)
        except Exception:
            continue
    return (0, 0, "", 0)


def probe_single_stream(url: str, referer: str = "") -> StreamQuality:
    """探测单条 .m3u8 或 .mp4 流的真实分辨率、码率、编码与下载速度。"""
    q = StreamQuality(stream_host=root_domain(url), probed_url=url)
    low = url.lower()
    req_hdrs = {"User-Agent": BROWSER_UA}
    if referer:
        req_hdrs["Referer"] = referer

    try:
        if ".mp4" in low and ".m3u8" not in low:
            data, elapsed = http_get_bytes(
                url, timeout=7, max_bytes=524_288,
                headers={"User-Agent": BROWSER_UA, "Range": "bytes=0-524287"},
            )
            q.dl_kbps = int((len(data) * 8) / elapsed / 1000)
            w, h, codec, br = ffprobe_bytes(data)
            if h == 0:
                w, h, codec, br = ffprobe_url(url)
            q.width, q.height, q.codec = w, h, codec
            if br > 0:
                q.bitrate_kbps = br
            return q

        # HLS M3U8 探测（支持最多 2 层 Master -> Media 跳转）
        cur_url = url
        m3u8_text = ""
        for _ in range(3):
            raw, _ = http_get_bytes(cur_url, timeout=6, max_bytes=250_000, headers={"User-Agent": BROWSER_UA})
            m3u8_text = raw.decode("utf-8", errors="ignore")
            if "#EXT-X-STREAM-INF" not in m3u8_text:
                break

            # Master Playlist：解析所有画质档位，选最高分辨率/码率
            lines = [ln.strip() for ln in m3u8_text.splitlines() if ln.strip()]
            best_variant = None  # (height, bw, width, next_url)
            for idx, ln in enumerate(lines):
                if ln.startswith("#EXT-X-STREAM-INF:"):
                    bw_m = re.search(r"AVERAGE-BANDWIDTH=(\d+)", ln) or re.search(r"BANDWIDTH=(\d+)", ln)
                    res_m = re.search(r"RESOLUTION=(\d+)x(\d+)", ln)
                    bw = int(bw_m.group(1)) if bw_m else 0
                    vw = int(res_m.group(1)) if res_m else 0
                    vh = int(res_m.group(2)) if res_m else 0
                    # 找下一条非注释行作为子播放列表 URL
                    nxt = ""
                    for j in range(idx + 1, len(lines)):
                        if not lines[j].startswith("#"):
                            nxt = urllib.parse.urljoin(cur_url, lines[j])
                            break
                    cand = (vh, bw, vw, nxt)
                    if best_variant is None or cand[:2] > best_variant[:2]:
                        best_variant = cand

            if not best_variant or not best_variant[3]:
                break
            vh, bw, vw, nxt = best_variant
            if vh > q.height:
                q.width, q.height = vw, vh
            if bw > 0:
                q.bitrate_kbps = max(q.bitrate_kbps, bw // 1000)
            cur_url = nxt

        if not m3u8_text or "#EXTINF" not in m3u8_text:
            # 没拿到标准切片列表，尝试让 ffprobe 直接兜底
            if q.height == 0:
                w, h, codec, br = ffprobe_url(cur_url)
                q.width, q.height, q.codec = w, h, codec
                if br > 0:
                    q.bitrate_kbps = max(q.bitrate_kbps, br)
            return q

        # Media Playlist：统计疑似插播广告断点（#EXT-X-DISCONTINUITY）
        q.ad_breaks = m3u8_text.count("#EXT-X-DISCONTINUITY")
        is_encrypted = bool(re.search(r"#EXT-X-KEY:.*METHOD=(?!NONE)", m3u8_text, re.IGNORECASE))

        # 提取第 1~3 个有效切片（跳过极短的 0.x 秒贴片）
        lines = [ln.strip() for ln in m3u8_text.splitlines() if ln.strip()]
        segments: list[tuple[float, str]] = []
        pending_dur: float | None = None
        for ln in lines:
            if ln.startswith("#EXTINF:"):
                m = re.match(r"#EXTINF:([0-9.]+)", ln)
                pending_dur = float(m.group(1)) if m else 4.0
            elif not ln.startswith("#") and pending_dur is not None:
                seg_url = urllib.parse.urljoin(cur_url, ln)
                segments.append((pending_dur, seg_url))
                pending_dur = None
                if len(segments) >= 4:
                    break

        if not segments:
            return q

        # 优先挑第 2 个切片（避开片头空帧/贴片），不足则取第 1 个
        seg_dur, seg_url = segments[1] if len(segments) >= 2 else segments[0]
        q.stream_host = root_domain(seg_url) or q.stream_host

        # 下载该切片（最大 2.5MB），既能测真实下载速度，也能估算真实码率并交给 ffprobe 验分辨率
        seg_bytes, dl_sec = http_get_bytes(
            seg_url, timeout=7, max_bytes=2_600_000, headers={"User-Agent": BROWSER_UA}
        )
        if seg_bytes:
            q.dl_kbps = int((len(seg_bytes) * 8) / dl_sec / 1000)
            if seg_dur > 0.2 and len(seg_bytes) < 2_550_000:
                est_kbps = int((len(seg_bytes) * 8) / seg_dur / 1000)
                if est_kbps > 0:
                    q.bitrate_kbps = est_kbps if q.bitrate_kbps == 0 else est_kbps

            if not is_encrypted:
                w, h, codec, br = ffprobe_bytes(seg_bytes[:786_432])
                if h > 0:
                    q.width, q.height, q.codec = w, h, codec
                if br > 0 and q.bitrate_kbps == 0:
                    q.bitrate_kbps = br

        # 若切片加密或本地 ffprobe 未解析出分辨率，让 ffprobe 直接解析 M3U8
        if q.height == 0 and FFPROBE_BIN:
            w, h, codec, br = ffprobe_url(cur_url, referer=referer)
            if h > 0:
                q.width, q.height, q.codec = w, h, codec
            if br > 0 and q.bitrate_kbps == 0:
                q.bitrate_kbps = br

    except Exception:
        if q.height == 0 and FFPROBE_BIN:
            w, h, codec, br = ffprobe_url(url, referer=referer)
            if h > 0:
                q.width, q.height, q.codec = w, h, codec
            if br > 0 and q.bitrate_kbps == 0:
                q.bitrate_kbps = br

    return q


def probe_api_site(site: dict, probe_quality: bool = True) -> ProbeResult:
    res = ProbeResult(site=site, is_web=False)
    api = str(site.get("api", "")).strip()
    if not api.startswith("http"):
        return res
    sep = "&" if "?" in api else "?"

    # 1) 校验 ac=list 分类是否干净、非广告试玩站
    try:
        raw1, _ = http_get_bytes(f"{api}{sep}ac=list&pg=1", timeout=7, max_bytes=300_000)
        j1 = json.loads(raw1.decode("utf-8", errors="ignore"))
        cls = j1.get("class") or []
        if len(cls) < 4:
            return res
        cls_names = [str(c.get("type_name", "")) for c in cls if isinstance(c, dict)]
        cls_text = " ".join(cls_names)
        bad_cls_cnt = len(SPAM_RE.findall(cls_text))
        mainstream_cnt = sum(1 for c in cls_names if MAINSTREAM_CAT_RE.search(c))
        if SPAM_RE.search(api):
            return res
        # 严格拦截纯成人/擦边站；若站点拥有 >= 8 个主流影视分类且不良旧分类占比 < 16%（<= 8 个），
        # 客户端 rust-core 运行期已自动隐藏这些旧分类，允许其作为主流高清影视源进入画质体检
        if mainstream_cnt < 2:
            return res
        if bad_cls_cnt >= 9 or (bad_cls_cnt >= 2 and (mainstream_cnt < 8 or bad_cls_cnt / max(len(cls_names), 1) >= 0.16)):
            return res
    except Exception:
        return res

    # 2) 校验 ac=videolist&pg=1（App 真实拉片接口），并记录片单指纹
    try:
        raw2, elapsed2 = http_get_bytes(f"{api}{sep}ac=videolist&pg=1", timeout=8, max_bytes=900_000)
        ms2 = int(elapsed2 * 1000)
        j2 = json.loads(raw2.decode("utf-8", errors="ignore"))
        lst = j2.get("list") or []
        if len(lst) < 3:
            return res

        sample_urls = extract_sample_streams(lst, limit=6)
        if not sample_urls:
            return res

        # 第 2 轮轻量测速（DNS/TLS 已热身）
        ms_best = ms2
        try:
            _, elapsed3 = http_get_bytes(f"{api}{sep}ac=list&pg=1", timeout=6, max_bytes=120_000)
            ms_best = min(ms2, int(elapsed3 * 1000))
        except Exception:
            pass

        res.healthy = True
        res.api_ms = ms_best

        # 提取马甲去重指纹：片名集合 + 非通用播放源标识
        for item in lst[:12]:
            if not isinstance(item, dict):
                continue
            nt = normalize_title(str(item.get("vod_name", "")))
            if nt:
                res.titles.add(nt)
            pf = str(item.get("vod_play_from", ""))
            for tok in pf.split("$$$"):
                tok_clean = tok.strip().lower()
                if tok_clean and tok_clean not in GENERIC_PLAY_FROM and len(tok_clean) >= 3:
                    res.play_froms.add(tok_clean)

        # 3) 抽样检测真实视频流画质（跨 $$$ 多线路最多试 6 条样本，跳过个别 404/失效/偶发 720P 片，取可播且画质最高的一条）
        if probe_quality:
            p_api = urllib.parse.urlparse(api)
            site_origin = f"{p_api.scheme}://{p_api.netloc}/"
            best_q = StreamQuality()
            for u in sample_urls[:6]:
                q = probe_single_stream(u, referer=site_origin)
                if (q.tier_score, q.short_side, q.bitrate_kbps, q.dl_kbps) > (
                    best_q.tier_score, best_q.short_side, best_q.bitrate_kbps, best_q.dl_kbps
                ):
                    best_q = q
                if best_q.short_side >= 980 and best_q.bitrate_kbps > 0 and best_q.dl_kbps > 0:
                    break
            res.quality = best_q

        return res
    except Exception:
        return res


def probe_web_site(site: dict) -> ProbeResult:
    res = ProbeResult(site=site, is_web=True)
    url = str(site.get("rule", {}).get("base_url", "")).strip()
    if not url.startswith("http"):
        return res
    times: list[int] = []
    for _ in range(2):
        try:
            data, elapsed = http_get_bytes(url, timeout=7, max_bytes=65_536, headers={"User-Agent": BROWSER_UA})
            if len(data) > 1500:
                times.append(int(elapsed * 1000))
        except Exception:
            pass
    if times:
        res.healthy = True
        res.api_ms = min(times)
    return res


def compute_score(r: ProbeResult) -> float:
    """综合打分：画质档位 > 真实码率/编码 > 流畅无卡顿 > 无插播广告 > 接口延迟。"""
    if not r.healthy:
        return -1e9
    if r.is_web:
        return 500.0 - min(r.api_ms, 5000) * 0.1

    q = r.quality
    score = float(q.tier_score)
    # 码率加分（同为 1080P 时，高码率更清晰；封顶 12Mbps 防止异常值）
    score += min(q.bitrate_kbps, 12_000) * 0.15
    # H.265/HEVC 同码率画质明显更锐利
    if q.codec in ("hevc", "h265", "av1"):
        score += 120.0
    # 实测下载速度跟不上视频码率时扣分（容易卡顿转圈）
    if q.dl_kbps > 0 and q.bitrate_kbps > 0 and q.dl_kbps < q.bitrate_kbps * 1.1:
        score -= 500.0
    # M3U8 切片插播断点扣分（越多越容易夹插播广告）
    score -= min(q.ad_breaks, 6) * 60.0
    # 接口响应速度微调
    score -= min(r.api_ms, 5000) * 0.12
    return round(score, 1)


def is_same_mirror_farm(a: ProbeResult, b: ProbeResult) -> bool:
    """判断两个健康 API 源是否属于同一个采集站马甲镜像。"""
    if a.is_web or b.is_web:
        return False
    # 1) 共享专属播放器标识（例如 360m3u8 / ffm3u8 / bfm3u8 / tyyszy / rym3u8 / yhm3u8 / ukm3u8）
    if a.play_froms and b.play_froms and (a.play_froms & b.play_froms):
        return True
    # 2) 若两家站点拥有各自不同的专属播放器标识且视频流 CDN 主域名完全不同，则属于独立资源站
    if (
        a.play_froms and b.play_froms
        and a.quality.stream_host and b.quality.stream_host
        and a.quality.stream_host != b.quality.stream_host
    ):
        return False
    # 3) 最新片单重合度 >= 65%（即使换了完全不同的域名和标识，内容一模一样也能抓出来）
    if len(a.titles) >= 5 and len(b.titles) >= 5:
        inter = len(a.titles & b.titles)
        union = len(a.titles | b.titles)
        if union > 0 and (inter / union) >= 0.65:
            return True
    return False


def dedupe_mirrors(sorted_healthy: list[ProbeResult], max_mirrors: int) -> tuple[list[ProbeResult], list[tuple[ProbeResult, ProbeResult]]]:
    """
    在已按综合分降序排好的健康源中做马甲去重：
    每个镜像家族最多保留 max_mirrors 个最优节点，其余记录为被淘汰的重复镜像。
    """
    if max_mirrors <= 0:
        return sorted_healthy, []

    clusters: list[list[ProbeResult]] = []
    kept: list[ProbeResult] = []
    dropped: list[tuple[ProbeResult, ProbeResult]] = []

    for item in sorted_healthy:
        matched_cluster = None
        for cl in clusters:
            if is_same_mirror_farm(item, cl[0]):
                matched_cluster = cl
                break
        if matched_cluster is None:
            clusters.append([item])
            kept.append(item)
        else:
            if len(matched_cluster) < max_mirrors:
                matched_cluster.append(item)
                kept.append(item)
            else:
                dropped.append((item, matched_cluster[0]))

    return kept, dropped


def clean_and_tag_name(name: str, quality: StreamQuality, tag_quality: bool) -> str:
    base = OLD_TAG_RE.sub(" ", name).strip()
    base = re.sub(r"\s{2,}", " ", base)
    if not base:
        base = "影视源"
    if tag_quality and quality.tier != "未知":
        return f"{base} [{quality.tier}]"
    return base


def ensure_unique_keys(sites: list[dict]) -> list[dict]:
    used: set[str] = set()
    out: list[dict] = []
    for s in sites:
        copy = dict(s)
        key = str(copy.get("key") or "").strip()
        if not key or key in used:
            host = urllib.parse.urlparse(str(copy.get("api", ""))).netloc.lower()
            base_key = re.sub(r"[^a-z0-9]+", "_", host).strip("_")[:28] or "site"
            cand = base_key
            idx = 2
            while cand in used:
                cand = f"{base_key}_{idx}"
                idx += 1
            key = cand
        used.add(key)
        copy["key"] = key
        out.append(copy)
    return out


def benchmark_site(site: dict, probe_quality: bool = True) -> ProbeResult:
    is_web = site.get("type") == 2 or isinstance(site.get("rule"), dict)
    res = probe_web_site(site) if is_web else probe_api_site(site, probe_quality=probe_quality)
    res.score = compute_score(res)
    return res


def main() -> int:
    parser = argparse.ArgumentParser(description="PrismCine 片源画质体检 + 马甲去重 + 综合排序")
    parser.add_argument("--dry-run", action="store_true", help="仅体检并打印报告，不修改 cinedeck.json")
    parser.add_argument("--no-quality", action="store_true", help="跳过真实流画质探测，仅测接口速度")
    parser.add_argument("--no-tag", action="store_true", help="不在片源名后追加 [4K]/[1080P] 清晰度标签")
    parser.add_argument("--max-mirrors", type=int, default=1, help="同一采集站马甲镜像最多保留几个节点（默认 1，0 为不去重）")
    parser.add_argument("--min-height", type=int, default=0, help="最低清晰度高度过滤（如 1080 仅保留 1080P 及以上）")
    parser.add_argument("--workers", type=int, default=16, help="并发探测线程数（默认 16）")
    args = parser.parse_args()

    if not SOURCES_JSON.exists():
        print("sources/cinedeck.json not found", file=sys.stderr)
        return 1

    pool = json.loads(SOURCES_JSON.read_text(encoding="utf-8-sig"))
    sites = pool.get("sites", [])
    probe_quality = not args.no_quality
    print(f"=== PrismCine 画质体检 + 马甲去重 + 综合排序 ({len(sites)} sites) ===")
    print(f"[Config] ffprobe={'已就绪' if FFPROBE_BIN else '未安装(降级为M3U8头/码率估算)'} | max_mirrors={args.max_mirrors} | min_height={args.min_height}")

    results: list[ProbeResult] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as ex:
        futs = [ex.submit(benchmark_site, s, probe_quality) for s in sites]
        for fut in concurrent.futures.as_completed(futs):
            results.append(fut.result())

    healthy = [r for r in results if r.healthy]
    failed = [r for r in results if not r.healthy]

    # 按综合画质分降序、延迟升序排列
    healthy.sort(key=lambda r: (-r.score, r.api_ms))

    # 可选最低清晰度过滤（仅当本机有 ffprobe 且确实测出分辨率时才剔除低清源；未装 ffprobe 或未能测出分辨率的源不误杀）
    if args.min_height > 0 and FFPROBE_BIN:
        min_short = int(args.min_height * 0.9)
        hi = [
            r for r in healthy
            if r.is_web
            or r.quality.long_side == 0
            or r.quality.short_side >= min_short
            or r.quality.long_side >= int(args.min_height * 1.65)
        ]
        api_hi = sum(1 for r in hi if not r.is_web)
        if api_hi >= 10:
            healthy = hi
        else:
            print(f"[Warn] 达到 {args.min_height}p 的 API 源仅 {api_hi} 个，跳过强过滤以防片源清空")

    # 马甲镜像去重
    deduped, dropped_mirrors = dedupe_mirrors(healthy, max_mirrors=args.max_mirrors)

    print(f"\n[Summary] 健康={len(healthy)}/{len(results)} | 失效/超时={len(failed)} | 剔除重复马甲={len(dropped_mirrors)} | 最终精选={len(deduped)}")
    print("\n[精选片源画质排行榜]")
    print(f"  {'#':>2}  {'档位':<6} {'实测分辨率':<11} {'码率':>8} {'下载速度':>9} {'编码':<5} {'延迟':>6} {'断点':>4}  {'名称'}")
    print("  " + "-" * 82)
    for idx, r in enumerate(deduped, 1):
        q = r.quality
        res_str = f"{q.width}x{q.height}" if q.height > 0 else "-"
        br_str = f"{q.bitrate_kbps}k" if q.bitrate_kbps > 0 else "-"
        dl_str = f"{q.dl_kbps}k" if q.dl_kbps > 0 else "-"
        codec_str = q.codec or "-"
        tier_str = "[Web]" if r.is_web else q.tier
        print(
            f"  {idx:02d}  {tier_str:<6} {res_str:<11} {br_str:>8} {dl_str:>9} {codec_str:<5} {r.api_ms:>4}ms {q.ad_breaks:>4}  {r.site.get('name')}"
        )

    if dropped_mirrors:
        print(f"\n[已折叠的重复马甲镜像 ({len(dropped_mirrors)} 个)]")
        for dup, leader in dropped_mirrors[:20]:
            print(f"  - {dup.site.get('name')} ({dup.api_ms}ms)  ==> 重复于 {leader.site.get('name')} ({leader.quality.tier}, {leader.api_ms}ms)")
        if len(dropped_mirrors) > 20:
            print(f"  ... 其余 {len(dropped_mirrors) - 20} 个重复镜像已省略")

    if args.dry_run:
        print("\n[Dry Run] 仅展示体检结果，未写入任何文件。")
        return 0

    # 防缩水护栏：如果海外 CI 机房或临时断网导致 API 源大幅缩水（跌破原数量 60% 或不足 15 个），保留原池避免误删国内好源
    orig_api = sum(1 for s in sites if not (s.get("type") == 2 or isinstance(s.get("rule"), dict)))
    new_api = sum(1 for r in deduped if not r.is_web)
    if (len(deduped) < 5 and len(sites) >= 5) or (orig_api >= 15 and new_api < max(10, int(orig_api * 0.6))):
        print(f"[Guard] 本次可用 API 源过少（{new_api}/{orig_api}），疑似海外机房限流或网络异常，保留原有 cinedeck.json 不覆盖。")
        return 0

    final_sites: list[dict] = []
    for r in deduped:
        entry = dict(r.site)
        if not r.is_web:
            entry["name"] = clean_and_tag_name(str(entry.get("name", "")), r.quality, tag_quality=not args.no_tag)
        final_sites.append(entry)

    final_sites = ensure_unique_keys(final_sites)
    pool["sites"] = final_sites
    encoded = json.dumps(pool, ensure_ascii=False, indent=2) + "\n"
    SOURCES_JSON.write_text(encoded, encoding="utf-8")
    if ASSETS_JSON.parent.exists():
        ASSETS_JSON.write_text(encoded, encoding="utf-8")
    print(f"\n[Done] 已按实测画质与速度保存 {len(final_sites)} 个去重精选源至 cinedeck.json & assets/cinedeck.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
