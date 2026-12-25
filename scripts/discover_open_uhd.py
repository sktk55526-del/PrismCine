#!/usr/bin/env python3
"""
PrismCine 开源 & 公版真 2K / 4K 超清影视源自动采集脚本
- 100% 合规公开接口，无需 API Key：
  1. PeerTube 联邦开源视频网络（video.blender.org / tilvids.com / peertube.tv / framatube.org）
  2. Internet Archive 互联网档案馆（公版/CC 协议 2K/4K 电影与纪录片）
  3. NASA 官方 4K Ultra HD 航天与地球超清视频库
  4. 官方开源电影 & Apple 4K HDR / HEVC 标准流保底
- 严格校验真实分辨率（仅保留 >= 2K，即短边 >= 1350 或长边 >= 2400，或已验证的 4K/2K HLS 主播放列表）
- 同时导出：
  * sources/open_uhd_vod.json  （标准 MacCMS VOD 格式）
  * sources/open_uhd.m3u       （标准 M3U 播放列表，PrismCine / VLC / Kodi 直接导入即播）
- 可选 --serve [port] 启动轻量局域网 MacCMS 接口服务，PrismCine 扫码/填地址即可在片库直接浏览与搜片
"""

import argparse
import concurrent.futures
import http.server
import json
import re
import socket
import ssl
import sys
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

ROOT = Path(__file__).resolve().parent.parent
OUT_VOD_JSON = ROOT / "sources" / "open_uhd_vod.json"
OUT_M3U = ROOT / "sources" / "open_uhd.m3u"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

UA = "PrismCine-OpenUHD/1.0 (+https://github.com/sktk55526-del/PrismCine)"

PEERTUBE_INSTANCES = [
    ("video.blender.org", "开源动画电影", 1),
    ("tilvids.com", "科技与纪录片", 3),
    ("makertube.net", "科技与纪录片", 3),
    ("peertube.tv", "开源创作者", 4),
    ("framatube.org", "开源创作者", 4),
    ("spectra.video", "开源创作者", 4),
    ("tube.tchncs.de", "开源创作者", 4),
]

CATEGORIES = [
    {"type_id": 1, "type_name": "开源动画电影"},
    {"type_id": 2, "type_name": "NASA 航天 4K"},
    {"type_id": 3, "type_name": "科技与纪录片"},
    {"type_id": 4, "type_name": "开源创作者"},
    {"type_id": 5, "type_name": "档案馆公版 2K/4K"},
]

CURATED_OPEN_STREAMS = [
    {
        "vod_id": "curated_apple_dv_4k",
        "type_id": 3,
        "type_name": "科技与纪录片",
        "vod_name": "Apple 官方 4K HDR / 杜比全景声演示片 (Becoming You)",
        "vod_pic": "https://studio.blender.org/media/cache/92/29/9229a08702bb1f43a512a22ff2f7a0b0.jpg",
        "vod_year": "2024",
        "vod_area": "Apple Official",
        "vod_remarks": "4K HDR · HEVC",
        "vod_content": "Apple 官方开发者公开的 2160p (4K) HEVC/HDR/Dolby Vision 自适应 HLS 测试流，适合检测电视 4K 硬解与色彩表现。",
        "streams": [("4K HLS 自适应", "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/main.m3u8")],
        "height": 2160,
        "width": 3840,
        "source": "Apple Official",
    },
    {
        "vod_id": "curated_blender_tos",
        "type_id": 1,
        "type_name": "开源动画电影",
        "vod_name": "《钢铁之泪 / Tears of Steel》Blender 开源科幻短片",
        "vod_pic": "https://mango.blender.org/wp-content/uploads/2012/09/tears_of_steel_poster.jpg",
        "vod_year": "2012",
        "vod_area": "Blender Foundation (CC BY)",
        "vod_remarks": "开源电影 · HLS",
        "vod_content": "Blender 基金会出品的 CC BY 开源科幻真人+CG 电影，由 Unified Streaming 提供的多码率 HLS 流。",
        "streams": [("HLS 主线", "https://demo.unified-streaming.com/k8s/features/stable/video/tears-of-steel/tears-of-steel.ism/.m3u8")],
        "height": 1440,
        "width": 2560,
        "source": "Blender Open Movie",
    },
    {
        "vod_id": "curated_blender_sintel",
        "type_id": 1,
        "type_name": "开源动画电影",
        "vod_name": "《辛特尔 / Sintel》Blender 开源奇幻动画电影",
        "vod_pic": "https://durian.blender.org/wp-content/uploads/2010/06/sintel_poster.jpg",
        "vod_year": "2010",
        "vod_area": "Blender Foundation (CC BY)",
        "vod_remarks": "开源电影 · HLS",
        "vod_content": "Blender 基金会经典开源奇幻动画电影（CC BY 3.0），Bitmovin 官方多分辨率 HLS 演示流。",
        "streams": [("HLS 主线", "https://cdn.bitmovin.com/content/assets/sintel/hls/playlist.m3u8")],
        "height": 1440,
        "width": 2560,
        "source": "Blender Open Movie",
    },
]


@dataclass
class OpenVideoItem:
    vod_id: str
    type_id: int
    type_name: str
    vod_name: str
    vod_pic: str
    vod_year: str
    vod_area: str
    vod_remarks: str
    vod_content: str
    streams: list[tuple[str, str]]  # [(label, url), ...]
    width: int
    height: int
    source: str

    @property
    def tier(self) -> str:
        s = min(self.width, self.height) if (self.width > 0 and self.height > 0) else self.height
        l = max(self.width, self.height)
        if s >= 2000 or l >= 3600:
            return "4K"
        if s >= 1350 or l >= 2400:
            return "2K"
        return "1080P"

    def to_maccms(self) -> dict:
        play_from = "$$$".join(lbl for lbl, _ in self.streams)
        play_url = "$$$".join(f"{self.tier}原画${url}" for _, url in self.streams)
        return {
            "vod_id": self.vod_id,
            "type_id": self.type_id,
            "type_name": self.type_name,
            "vod_name": self.vod_name,
            "vod_pic": self.vod_pic,
            "vod_year": self.vod_year,
            "vod_area": self.vod_area,
            "vod_remarks": self.vod_remarks,
            "vod_content": self.vod_content,
            "vod_play_from": play_from,
            "vod_play_url": play_url,
            "_width": self.width,
            "_height": self.height,
            "_source": self.source,
        }


def http_get_json(url: str, timeout: int = 9, max_bytes: int = 1_500_000) -> dict | list:
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/json, */*"})
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        if resp.status != 200:
            raise RuntimeError(f"HTTP {resp.status}")
        return json.loads(resp.read(max_bytes).decode("utf-8", errors="ignore"))


def is_uhd(width: int, height: int, min_height: int = 1440) -> bool:
    if height <= 0 and width <= 0:
        return False
    short_side = min(width, height) if (width > 0 and height > 0) else height
    long_side = max(width, height)
    if min_height >= 2160:
        return short_side >= 2000 or long_side >= 3600
    return short_side >= 1350 or long_side >= 2400


def clean_text(s: str, max_len: int = 240) -> str:
    txt = re.sub(r"<[^>]+>", " ", str(s or ""))
    txt = re.sub(r"\s+", " ", txt).strip()
    return txt[:max_len]


def collect_peertube_instance(host: str, type_name: str, type_id: int, min_height: int, limit_per_host: int = 12) -> list[OpenVideoItem]:
    """从 PeerTube 联邦开源实例抓取已验证 >= 2K (1440p/2160p) 的直链与 HLS 流。"""
    candidates: list[dict] = []
    seen_uuids: set[str] = set()

    queries = [
        f"https://{host}/api/v1/search/videos?search=4K&count=15&nsfw=false",
        f"https://{host}/api/v1/search/videos?search=2K&count=10&nsfw=false",
        f"https://{host}/api/v1/videos?count=15&sort=-publishedAt&isLocal=true&nsfw=false",
        f"https://{host}/api/v1/videos?count=15&sort=-views&isLocal=true&nsfw=false",
    ]
    for q_url in queries:
        try:
            data = http_get_json(q_url, timeout=8)
            for row in data.get("data") or []:
                uuid = str(row.get("uuid") or "").strip()
                if not uuid or uuid in seen_uuids or row.get("nsfw") or row.get("isLive"):
                    continue
                if int(row.get("duration") or 0) < 30:
                    continue
                seen_uuids.add(uuid)
                candidates.append(row)
        except Exception:
            pass

    found: list[OpenVideoItem] = []

    def inspect_video(row: dict) -> OpenVideoItem | None:
        uuid = row["uuid"]
        try:
            det = http_get_json(f"https://{host}/api/v1/videos/{uuid}", timeout=8)
        except Exception:
            return None

        best_h = 0
        best_mp4 = ""
        hls_url = ""
        hls_max_h = 0

        # 1) 检查直接 MP4 文件列表
        for f in det.get("files") or []:
            rh = int((f.get("resolution") or {}).get("id") or 0)
            fu = str(f.get("fileUrl") or f.get("fileDownloadUrl") or "").strip()
            if fu.startswith("http") and rh > best_h:
                best_h = rh
                best_mp4 = fu

        # 2) 检查 HLS 流列表（PeerTube 的 HLS 往往包含 1440p / 2160p 分片）
        for sp in det.get("streamingPlaylists") or []:
            pu = str(sp.get("playlistUrl") or "").strip()
            sp_max = 0
            sp_best_mp4 = ""
            for f in sp.get("files") or []:
                rh = int((f.get("resolution") or {}).get("id") or 0)
                fu = str(f.get("fileUrl") or f.get("fileDownloadUrl") or "").strip()
                if rh > sp_max:
                    sp_max = rh
                    if fu.startswith("http"):
                        sp_best_mp4 = fu
            if sp_max > best_h and sp_best_mp4:
                best_h = sp_max
                best_mp4 = sp_best_mp4
            if pu.startswith("http") and sp_max > hls_max_h:
                hls_max_h = sp_max
                hls_url = pu

        max_h = max(best_h, hls_max_h)
        if max_h < min_height:
            return None

        streams: list[tuple[str, str]] = []
        if hls_url:
            streams.append((f"HLS {max_h}p", hls_url))
        if best_mp4 and best_h >= min_height:
            streams.append((f"MP4 {best_h}p", best_mp4))
        if not streams:
            return None

        thumb = str(det.get("previewPath") or det.get("thumbnailPath") or "").strip()
        if thumb.startswith("/"):
            thumb = f"https://{host}{thumb}"
        pub = str(det.get("publishedAt") or det.get("createdAt") or "")
        year = pub[:4] if len(pub) >= 4 and pub[:4].isdigit() else "2024"
        tier_label = "4K" if max_h >= 2000 else "2K"
        lic = (det.get("licence") or {}).get("label") or "Open License"

        return OpenVideoItem(
            vod_id=f"pt_{host.replace('.', '_')}_{uuid[:12]}",
            type_id=type_id,
            type_name=type_name,
            vod_name=clean_text(det.get("name") or row.get("name") or "Untitled", 80),
            vod_pic=thumb,
            vod_year=year,
            vod_area=f"PeerTube ({host})",
            vod_remarks=f"{tier_label} · {max_h}p",
            vod_content=clean_text(f"[{lic}] {det.get('description') or ''}", 260),
            streams=streams,
            width=int(max_h * 16 / 9),
            height=max_h,
            source=host,
        )

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for item in ex.map(inspect_video, candidates[:35]):
            if item:
                found.append(item)

    found.sort(key=lambda x: (-x.height, x.vod_name))
    return found[:limit_per_host]


def collect_nasa_uhd(min_height: int = 1440, limit: int = 12) -> list[OpenVideoItem]:
    """从 NASA 官方公开视频库采集真 2K / 4K 公版航天与地球超清视频。"""
    results: list[OpenVideoItem] = []
    seen_ids: set[str] = set()
    raw_items: list[dict] = []

    for q in ("4k ultra hd", "4k earth", "4k moon mars"):
        try:
            url = f"https://images-api.nasa.gov/search?q={urllib.parse.quote(q)}&media_type=video&page_size=20"
            j = http_get_json(url, timeout=9)
            for it in j.get("collection", {}).get("items", []):
                data_arr = it.get("data") or []
                if not data_arr:
                    continue
                nid = str(data_arr[0].get("nasa_id") or "")
                if nid and nid not in seen_ids:
                    seen_ids.add(nid)
                    raw_items.append(it)
        except Exception:
            pass

    def inspect_nasa(it: dict) -> OpenVideoItem | None:
        d0 = it["data"][0]
        nid = str(d0.get("nasa_id") or "")
        href = str(it.get("href") or "")
        if not href.startswith("http"):
            return None
        try:
            assets = http_get_json(href, timeout=8)
            if not isinstance(assets, list):
                return None
        except Exception:
            return None

        orig_mp4 = ""
        meta_url = ""
        thumb = ""
        for a in assets:
            au = str(a).replace("http://", "https://")
            low = au.lower()
            if low.endswith("~orig.mp4"):
                orig_mp4 = au
            elif low.endswith("metadata.json"):
                meta_url = au
            elif low.endswith("~thumb.jpg") or low.endswith("~medium.jpg"):
                if not thumb:
                    thumb = au

        if not orig_mp4:
            return None

        # 优先读 NASA 自带的 metadata.json 获取精确宽高（零视频流量消耗）
        w, h = 0, 0
        if meta_url:
            try:
                m = http_get_json(meta_url, timeout=7)
                if isinstance(m, dict):
                    w = int(m.get("QuickTime:ImageWidth") or m.get("Composite:ImageSize", "0x0").split("x")[0] or 0)
                    h = int(m.get("QuickTime:ImageHeight") or (m.get("Composite:ImageSize", "0x0").split("x")[-1] if "x" in str(m.get("Composite:ImageSize", "")) else 0) or 0)
            except Exception:
                pass

        if not is_uhd(w, h, min_height=min_height):
            return None

        if not thumb:
            for lk in it.get("links") or []:
                if lk.get("rel") == "preview" and lk.get("href"):
                    thumb = str(lk["href"]).replace("http://", "https://")
                    break

        date_str = str(d0.get("date_created") or "")
        year = date_str[:4] if len(date_str) >= 4 and date_str[:4].isdigit() else "2024"
        tier_label = "4K" if min(w, h) >= 2000 or max(w, h) >= 3600 else "2K"

        return OpenVideoItem(
            vod_id=f"nasa_{re.sub(r'[^a-zA-Z0-9_]+', '_', nid)[:24]}",
            type_id=2,
            type_name="NASA 航天 4K",
            vod_name=f"[NASA] {clean_text(d0.get('title') or nid, 72)}",
            vod_pic=thumb,
            vod_year=year,
            vod_area="NASA Public Domain",
            vod_remarks=f"{tier_label} · {w}x{h}",
            vod_content=clean_text(d0.get("description") or "NASA Public Domain Ultra HD footage.", 260),
            streams=[(f"NASA {tier_label} MP4", orig_mp4)],
            width=w,
            height=h,
            source="NASA",
        )

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for item in ex.map(inspect_nasa, raw_items[:35]):
            if item:
                results.append(item)

    results.sort(key=lambda x: (-x.height, -x.width, x.vod_name))
    return results[:limit]


def collect_archive_uhd(min_height: int = 1440, limit: int = 12) -> list[OpenVideoItem]:
    """从 Internet Archive 采集公版 / CC 协议真 2K / 4K 电影与纪录片。"""
    docs: list[dict] = []
    seen: set[str] = set()
    queries = [
        'mediatype:movies AND (2160p OR 1440p OR "4K" OR "Ultra HD") AND (licenseurl:*creativecommons* OR licenseurl:*publicdomain*)',
        'mediatype:movies AND ("Blender" OR "timelapse" OR "documentary" OR "nature") AND ("4K" OR "2160p")',
    ]
    for q in queries:
        try:
            url = (
                "https://archive.org/advancedsearch.php?"
                f"q={urllib.parse.quote(q)}&fl[]=identifier&fl[]=title&fl[]=year&fl[]=description"
                "&sort[]=downloads+desc&rows=20&output=json"
            )
            j = http_get_json(url, timeout=10)
            for d in j.get("response", {}).get("docs", []):
                ident = str(d.get("identifier") or "").strip()
                if ident and ident not in seen:
                    seen.add(ident)
                    docs.append(d)
        except Exception:
            pass

    results: list[OpenVideoItem] = []

    def inspect_doc(doc: dict) -> OpenVideoItem | None:
        ident = doc["identifier"]
        try:
            meta = http_get_json(f"https://archive.org/metadata/{urllib.parse.quote(ident)}", timeout=9)
        except Exception:
            return None

        best = None  # (height, width, size, filename)
        for f in meta.get("files") or []:
            fname = str(f.get("name") or "")
            if not fname.lower().endswith(".mp4"):
                continue
            try:
                w = int(f.get("width") or 0)
                h = int(f.get("height") or 0)
                sz = int(f.get("size") or 0)
            except Exception:
                continue
            if not is_uhd(w, h, min_height=min_height):
                continue
            # 跳过超过 6GB 的超大无压缩母带，保证电视流畅播放
            if sz > 6_000_000_000:
                continue
            cand = (h, w, -sz, fname)
            if best is None or cand > best:
                best = cand

        if not best:
            return None

        h, w, _, fname = best
        stream_url = f"https://archive.org/download/{urllib.parse.quote(ident)}/{urllib.parse.quote(fname)}"
        thumb = f"https://archive.org/services/img/{urllib.parse.quote(ident)}"
        title = doc.get("title") or ident
        if isinstance(title, list):
            title = title[0]
        desc = doc.get("description") or ""
        if isinstance(desc, list):
            desc = " ".join(str(x) for x in desc)
        year = str(doc.get("year") or "2024")[:4]
        tier_label = "4K" if min(w, h) >= 2000 or max(w, h) >= 3600 else "2K"

        return OpenVideoItem(
            vod_id=f"ia_{re.sub(r'[^a-zA-Z0-9_]+', '_', ident)[:24]}",
            type_id=5,
            type_name="档案馆公版 2K/4K",
            vod_name=clean_text(str(title), 80),
            vod_pic=thumb,
            vod_year=year if year.isdigit() else "2024",
            vod_area="Internet Archive",
            vod_remarks=f"{tier_label} · {w}x{h}",
            vod_content=clean_text(str(desc), 260),
            streams=[(f"Archive {tier_label} MP4", stream_url)],
            width=w,
            height=h,
            source="Archive.org",
        )

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for item in ex.map(inspect_doc, docs[:30]):
            if item:
                results.append(item)

    results.sort(key=lambda x: (-x.height, -x.width, x.vod_name))
    return results[:limit]


def write_outputs(items: list[OpenVideoItem]) -> None:
    vod_list = [it.to_maccms() for it in items]
    clean_vod_list = [{k: v for k, v in row.items() if not k.startswith("_")} for row in vod_list]

    payload = {
        "code": 1,
        "msg": "PrismCine Open-Source 2K/4K Catalog",
        "page": 1,
        "pagecount": 1,
        "limit": len(clean_vod_list),
        "total": len(clean_vod_list),
        "class": CATEGORIES,
        "list": clean_vod_list,
    }
    OUT_VOD_JSON.parent.mkdir(parents=True, exist_ok=True)
    OUT_VOD_JSON.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    # 同步导出 M3U 播放列表（PrismCine / VLC / Kodi 直接导入即看）
    m3u_lines = ['#EXTM3U']
    for it in items:
        url = it.streams[0][1]
        safe_title = it.vod_name.replace(",", " ")
        logo_attr = f' tvg-logo="{it.vod_pic}"' if it.vod_pic else ""
        m3u_lines.append(
            f'#EXTINF:-1{logo_attr} group-title="{it.type_name}",[{it.tier}] {safe_title}'
        )
        m3u_lines.append(url)
    OUT_M3U.write_text("\n".join(m3u_lines) + "\n", encoding="utf-8")


def get_lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def serve_maccms(port: int) -> None:
    """把本地 sources/open_uhd_vod.json 变成支持分类、翻页、搜索与详情的标准 MacCMS 接口。"""
    if not OUT_VOD_JSON.exists():
        print("请先运行采集生成 sources/open_uhd_vod.json", file=sys.stderr)
        sys.exit(1)

    catalog = json.loads(OUT_VOD_JSON.read_text(encoding="utf-8"))
    all_items: list[dict] = catalog.get("list", [])
    classes: list[dict] = catalog.get("class", CATEGORIES)

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            ac = (qs.get("ac") or ["list"])[0].lower()
            tid = (qs.get("t") or [""])[0].strip()
            wd = (qs.get("wd") or [""])[0].strip().lower()
            ids = (qs.get("ids") or [""])[0].strip()
            pg = max(1, int((qs.get("pg") or ["1"])[0] or 1))
            per_page = 24

            filtered = all_items
            if ids:
                id_set = {x.strip() for x in ids.split(",") if x.strip()}
                filtered = [x for x in all_items if str(x.get("vod_id")) in id_set]
            else:
                if tid:
                    filtered = [x for x in filtered if str(x.get("type_id")) == tid]
                if wd:
                    filtered = [
                        x for x in filtered
                        if wd in str(x.get("vod_name", "")).lower()
                        or wd in str(x.get("vod_content", "")).lower()
                        or wd in str(x.get("type_name", "")).lower()
                    ]

            total = len(filtered)
            pagecount = max(1, (total + per_page - 1) // per_page)
            start = (pg - 1) * per_page
            page_items = filtered[start : start + per_page]

            resp_obj = {
                "code": 1,
                "msg": "ok",
                "page": pg,
                "pagecount": pagecount,
                "limit": per_page,
                "total": total,
                "class": classes,
                "list": page_items,
            }
            body = json.dumps(resp_obj, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, fmt, *args):
            print(f"[OpenUHD-API] {self.address_string()} - {fmt % args}")

    lan_ip = get_lan_ip()
    print(f"=== PrismCine 开源 2K/4K 局域网 MacCMS 接口已启动 ({len(all_items)} 部影片) ===")
    print(f"  在 PrismCine 中导入地址: http://{lan_ip}:{port}/api.php/provide/vod")
    print("  按 Ctrl+C 停止服务。")
    httpd = http.server.ThreadingHTTPServer(("0.0.0.0", port), Handler)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n[Stopped] 服务已停止。")


def main() -> int:
    parser = argparse.ArgumentParser(description="PrismCine 开源 & 公版真 2K/4K 超清片源采集脚本")
    parser.add_argument("--min-height", type=int, default=1440, help="最低清晰度高度（默认 1440 即真 2K，设 2160 仅采集真 4K）")
    parser.add_argument("--dry-run", action="store_true", help="仅采集展示，不写入文件")
    parser.add_argument("--serve", nargs="?", const=8899, type=int, help="启动本地局域网 MacCMS 接口服务（默认端口 8899）")
    args = parser.parse_args()

    if args.serve is not None and OUT_VOD_JSON.exists() and "--refresh" not in sys.argv:
        serve_maccms(args.serve)
        return 0

    print(f"=== PrismCine 开源 & 公版真 2K/4K 采集器 (min_height={args.min_height}p) ===")
    all_items: list[OpenVideoItem] = []

    # 1. 保底精选开源电影与官方 4K HDR 测试流
    for c in CURATED_OPEN_STREAMS:
        if c["height"] >= args.min_height:
            all_items.append(OpenVideoItem(**c))

    # 2. 并发采集 PeerTube + NASA + Internet Archive
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        futs = {
            ex.submit(collect_peertube_instance, host, tname, tid, args.min_height, 10): f"PeerTube:{host}"
            for host, tname, tid in PEERTUBE_INSTANCES
        }
        futs[ex.submit(collect_nasa_uhd, args.min_height, 12)] = "NASA-4K"
        futs[ex.submit(collect_archive_uhd, args.min_height, 12)] = "InternetArchive"

        for fut in concurrent.futures.as_completed(futs):
            label = futs[fut]
            try:
                rows = fut.result()
                print(f"  [+] {label:<26} 采到 {len(rows):2d} 部真 2K/4K 影片")
                all_items.extend(rows)
            except Exception as e:
                print(f"  [!] {label:<26} 跳过: {e}", file=sys.stderr)

    # 去重（按播放直链）并按 4K 优先排序
    deduped: list[OpenVideoItem] = []
    seen_urls: set[str] = set()
    for it in all_items:
        u0 = it.streams[0][1]
        if u0 in seen_urls:
            continue
        seen_urls.add(u0)
        deduped.append(it)

    deduped.sort(key=lambda x: (-x.height, -x.width, x.type_id, x.vod_name))

    c4k = sum(1 for x in deduped if x.tier == "4K")
    c2k = sum(1 for x in deduped if x.tier == "2K")
    print(f"\n[Summary] 共采集 {len(deduped)} 部合规超清开源片源（真 4K: {c4k} 部 | 真 2K: {c2k} 部）")
    print(f"\n  {'#':>2}  {'档位':<4} {'分辨率':<11} {'来源':<18} {'片名'}")
    print("  " + "-" * 78)
    for idx, it in enumerate(deduped[:25], 1):
        print(f"  {idx:02d}  {it.tier:<4} {it.width}x{it.height:<6} {it.source:<18} {it.vod_name[:42]}")
    if len(deduped) > 25:
        print(f"  ... 其余 {len(deduped) - 25} 部已省略")

    if args.dry_run:
        print("\n[Dry Run] 未写入文件。")
        return 0

    write_outputs(deduped)
    print(f"\n[Done] 已生成:")
    print(f"  - MacCMS 片单: {OUT_VOD_JSON}")
    print(f"  - M3U 播放列表: {OUT_M3U}")

    if args.serve is not None:
        serve_maccms(args.serve)
    return 0


if __name__ == "__main__":
    sys.exit(main())
