#!/usr/bin/env python3
"""
PrismCine 每日全球 + 国内直播源自动搜集与真实验活脚本
- 聚合国内央视/卫视 IPv4 极速源 + GitHub 近半年活跃 IPTV 仓 + iptv-org 全球官方分类/地区源
- 严格过滤成人/违规频道，按分组并发真实验活（HTTP 200 且有真实流字节）
- 生成：
  1) sources/live_global.m3u（全球直播精选：港澳台、国际新闻、全球体育、海外影视、日韩欧美、纪录片、音乐）
  2) sources/live.m3u（国内央视/卫视 + 全球精选合并版，App 免重装直接生效）
"""

import concurrent.futures
import datetime
import json
import os
import re
import ssl
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LIVE_M3U = ROOT / "sources" / "live.m3u"
LIVE_GLOBAL_M3U = ROOT / "sources" / "live_global.m3u"
LIVE_HKMT_M3U = ROOT / "sources" / "live_hkmt.m3u"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) PrismCine-IPTV/1.0"
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()

NSFW_RE = re.compile(
    r"(adult|xxx|porn|sex|18\+|nsfw|hentai|erotic|playboy|brazzers|hustler|"
    r"成人|伦理|福利|情色|色情|三级|写真|私密|午夜|无码|有码|"
    r"ntd\s*tv|ntdtv|新唐人|大纪元|supreme\s*master|"
    r"antiserver\.kuwo\.cn|music_|\.mp3(\?|$)|\.aac(\?|$)|\.swf(\?|$)|_audio\.m3u8|/audio/|r\.jdshipin\.com|gd\.wsd\.gd\.cn:1698)",
    re.IGNORECASE,
)

# 国内高质量 IPv4 央视/卫视基线源
CN_BASE_FEEDS = [
    "https://live.zbds.top/tv/iptv4.m3u",
    "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
]

# 港澳台频道识别关键词（精准匹配，避免误伤“凤凰传奇”等音乐）
HKMT_RE = re.compile(
    r"(港澳|香港|澳门|澳門|台湾|台灣|翡翠|明珠|本港|凤凰卫视|凤凰中文|凤凰资讯|凤凰香港|"
    r"鳳凰衛視|鳳凰中文|鳳凰資訊|鳳凰香港|viutv|tvb|rthk|hoy|nowtv|"
    r"澳视|澳視|澳亚|澳亞|莲花|蓮花|东森|東森|三立|民视|民視|中天|中视|中視|华视|華視|"
    r"台视|台視|纬来|緯來|年代|壹新闻|壹新聞|非凡|公视|公視|大爱|大愛|寰宇|镜新闻|鏡新聞|"
    r"八大|龙祥|龍祥|好莱坞|好萊塢|星卫|星衛|美亚|美亞|天映|hbo|axn|cinemax|star movies)",
    re.IGNORECASE,
)

# 核心高频港澳台台名（允许跨洋测速门槛略宽，避免 GitHub 美国节点误杀广东/香港优质中转源）
CORE_HKMT_RE = re.compile(
    r"(翡翠|明珠|tvb|viutv|hoy|无线新闻|港台电视|凤凰|澳视|澳门|东森|三立|中天|民视|纬来|tvbs)",
    re.IGNORECASE,
)

# 港澳台专属与综合上游源（全量测活后写入 live_hkmt.m3u，并合并入 live_global.m3u / live.m3u）
HKMT_FEEDS: list[tuple[str, bool, int]] = [
    # (URL, 是否需要用 HKMT_RE 过滤, 最多抽样数)
    ("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlists/playlist_hong_kong.m3u8", False, 60),
    ("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlists/playlist_taiwan.m3u8", False, 80),
    ("https://iptv-org.github.io/iptv/countries/hk.m3u", False, 80),
    ("https://iptv-org.github.io/iptv/countries/mo.m3u", False, 40),
    ("https://iptv-org.github.io/iptv/countries/tw.m3u", False, 100),
    ("https://raw.githubusercontent.com/suxuang/myIPTV/main/ipv4.m3u", True, 140),
    ("https://raw.githubusercontent.com/YanG-1989/m3u/main/Gather.m3u", True, 140),
    ("https://raw.githubusercontent.com/Kimentanm/aptv/master/m3u/iptv.m3u", True, 140),
    ("https://raw.githubusercontent.com/CCSH/IPTV/main/live.txt", True, 140),
    ("https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u", True, 140),
    ("https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u", True, 140),
    ("https://raw.githubusercontent.com/YueChan/Live/main/IPTV.m3u", True, 140),
]

# 高速实测港澳台种子流（每次依然经过真切片验活，不盲信，只确保优先进入测活池）
CURATED_HKMT_SEEDS: list[dict] = [
    {"name": "TVB翡翠台", "group": "港澳台频道", "logo": "https://live.fanmingming.cn/tv/翡翠台.png", "url": "https://cdn6.cc.cd/163189/fct"},
    {"name": "无线新闻", "group": "港澳台频道", "logo": "https://gitee.com/suxuang/logo/raw/master/mylogo/无线新闻.png", "url": "https://h5cdn3.kylintv.tv/live/tvbnews_iphone.m3u8"},
    {"name": "无线新闻", "group": "港澳台频道", "logo": "https://gitee.com/suxuang/logo/raw/master/mylogo/无线新闻.png", "url": "https://cdn6.cc.cd/163189/wxxwt"},
    {"name": "无线新闻", "group": "港澳台频道", "logo": "https://gitee.com/suxuang/logo/raw/master/mylogo/无线新闻.png", "url": "http://128.14.206.166/pull-f5.flive.douyincdn.com/live/wxxw.flv"},
    {"name": "ViuTV", "group": "港澳台频道", "logo": "https://gitee.com/suxuang/logo/raw/master/mylogo/ViuTV.png", "url": "http://128.14.206.166/pull-f5.flive.douyincdn.com/live/viu.flv"},
    {"name": "凤凰中文", "group": "港澳台频道", "logo": "https://live.fanmingming.cn/tv/凤凰卫视中文台.png", "url": "https://cdn6.cc.cd/163189/fhzw"},
    {"name": "凤凰资讯", "group": "港澳台频道", "logo": "https://live.fanmingming.cn/tv/凤凰卫视资讯台.png", "url": "https://cdn6.cc.cd/163189/fhzx"},
    {"name": "凤凰香港", "group": "港澳台频道", "logo": "https://live.fanmingming.cn/tv/凤凰卫视香港台.png", "url": "https://cdn6.cc.cd/163189/fhhk"},
]

# 全球权威开源 IPTV 分类/地区源 (iptv-org)
GLOBAL_FEEDS: list[tuple[str, str, int]] = [
    # (中文分组名, M3U URL, 每组最多抽样测活数)
    ("华语国际", "https://iptv-org.github.io/iptv/countries/sg.m3u", 25),
    ("国际新闻", "https://iptv-org.github.io/iptv/categories/news.m3u", 60),
    ("全球体育", "https://iptv-org.github.io/iptv/categories/sports.m3u", 55),
    ("海外影视", "https://iptv-org.github.io/iptv/categories/movies.m3u", 55),
    ("全球纪录", "https://iptv-org.github.io/iptv/categories/documentary.m3u", 45),
    ("全球音乐", "https://iptv-org.github.io/iptv/categories/music.m3u", 40),
    ("日本频道", "https://iptv-org.github.io/iptv/countries/jp.m3u", 45),
    ("韩国频道", "https://iptv-org.github.io/iptv/countries/kr.m3u", 45),
    ("欧美精选", "https://iptv-org.github.io/iptv/countries/us.m3u", 50),
    ("欧美精选", "https://iptv-org.github.io/iptv/countries/uk.m3u", 40),
]

GROUP_CAP = {
    "港澳台频道": 120,
    "华语国际": 15,
    "国际新闻": 35,
    "全球体育": 30,
    "海外影视": 30,
    "全球纪录": 25,
    "全球音乐": 20,
    "日本频道": 25,
    "韩国频道": 25,
    "欧美精选": 35,
}


def http_get(url: str, timeout: int = 10, max_bytes: int = 2_000_000, github_api: bool = False) -> str:
    headers = {"User-Agent": UA}
    if github_api:
        headers["Accept"] = "application/vnd.github+json"
        if GITHUB_TOKEN:
            headers["Authorization"] = f"Bearer {GITHUB_TOKEN}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as r:
        return r.read(max_bytes).decode("utf-8", errors="ignore")


def parse_m3u(text: str, override_group: str | None = None) -> list[dict]:
    channels: list[dict] = []
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    cur_name = ""
    cur_group = override_group or "其他频道"
    cur_logo = ""

    for ln in lines:
        if ln.startswith("#EXTINF"):
            gm = re.search(r'group-title="([^"]*)"', ln)
            lm = re.search(r'tvg-logo="([^"]*)"', ln)
            if not override_group and gm and gm.group(1).strip():
                cur_group = gm.group(1).strip()
            cur_logo = lm.group(1).strip() if lm else ""
            cur_name = ln.rsplit(",", 1)[-1].strip() if "," in ln else "未知频道"
        elif ln.startswith("http://") or ln.startswith("https://"):
            if cur_name and not NSFW_RE.search(f"{cur_name} {cur_group} {ln}"):
                channels.append({
                    "name": cur_name,
                    "group": override_group or cur_group,
                    "logo": cur_logo,
                    "url": ln,
                })
            cur_name = ""
            cur_logo = ""
        elif ",http" in ln and not ln.startswith("#"):
            name, url = ln.split(",", 1)
            name, url = name.strip(), url.strip()
            if name and url.startswith("http") and not NSFW_RE.search(f"{name} {cur_group} {url}"):
                channels.append({
                    "name": name,
                    "group": override_group or cur_group,
                    "logo": "",
                    "url": url,
                })
    return channels


def discover_recent_github_iptv(days: int = 180) -> list[str]:
    """搜索 GitHub 近半年活跃更新的港澳台/国内/全球 IPTV 仓库 m3u/txt 直链。"""
    cutoff = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=days)).strftime("%Y-%m-%d")
    urls: list[str] = []
    seen_repos: set[str] = set()
    for kw in ("港澳台 iptv m3u", "iptv m3u ipv4", "iptv global m3u", "iptv tvbox m3u"):
        q = urllib.parse.quote(f"{kw} pushed:>={cutoff}")
        api = f"https://api.github.com/search/repositories?q={q}&sort=updated&order=desc&per_page=8"
        try:
            data = json.loads(http_get(api, timeout=8, github_api=True))
            for item in data.get("items", []):
                fn = item.get("full_name", "")
                br = item.get("default_branch", "main")
                desc = f"{fn} {item.get('description') or ''}"
                if not fn or fn in seen_repos or NSFW_RE.search(desc) or fn.lower() == "sktk55526-del/prismcine":
                    continue
                seen_repos.add(fn)
                for cand in ("live_gangtai.m3u", "live.m3u", "iptv.m3u", "ipv4.m3u", "result.m3u", "live.txt"):
                    urls.append(f"https://raw.githubusercontent.com/{fn}/{br}/{cand}")
        except Exception as e:
            print(f"[GitHub IPTV Search] '{kw}' skipped: {e}", file=sys.stderr)
    return urls


def probe_stream(ch: dict) -> dict | None:
    """深度真实验活直播流：
    1. 必须 HTTP 200 且非 HTML 报错页；
    2. 若为 .m3u8 清单，必须顺藤摸瓜拉取第一片真实 .ts 视频切片（≥2KB）且实测速度 ≥120 KB/s，彻底消灭“清单 200 但切片 404/空包/龟速”的假活台！
    3. 首包+首片总耗时 ≤4.0s，确保点开即播不卡顿。
    """
    u = ch["url"]
    is_core_hkmt = bool(CORE_HKMT_RE.search(ch.get("name", "")))
    max_ms = 5000 if is_core_hkmt else 4000
    min_kbps = 100.0 if is_core_hkmt else 120.0
    t0 = time.time()
    try:
        req = urllib.request.Request(u, headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=5.5 if is_core_hkmt else 4.5, context=SSL_CTX) as r:
            if r.status != 200:
                return None
            final_url = r.geturl()
            head = r.read(65536)
            if len(head) < 32:
                return None
            low = head[:120].lower()
            if b"<html" in low or b"<!doctype" in low:
                return None

            if b"#EXTM3U" in head[:256]:
                text = head.decode("utf-8", errors="ignore")
                seg_lines = [l.strip() for l in text.splitlines() if l.strip() and not l.startswith("#")]
                if not seg_lines:
                    return None
                seg_url = urllib.parse.urljoin(final_url, seg_lines[0])
                if ".m3u8" in seg_url.lower() and "#EXT-X-STREAM-INF" in text:
                    req2 = urllib.request.Request(seg_url, headers={"User-Agent": UA})
                    with urllib.request.urlopen(req2, timeout=5.0, context=SSL_CTX) as r2:
                        if r2.status != 200:
                            return None
                        sub_final = r2.geturl()
                        sub_text = r2.read(65536).decode("utf-8", errors="ignore")
                        sub_lines = [l.strip() for l in sub_text.splitlines() if l.strip() and not l.startswith("#")]
                        if not sub_lines:
                            return None
                        seg_url = urllib.parse.urljoin(sub_final, sub_lines[0])
                t_seg = time.time()
                req_s = urllib.request.Request(seg_url, headers={"User-Agent": UA})
                with urllib.request.urlopen(req_s, timeout=5.0, context=SSL_CTX) as rs:
                    if rs.status != 200:
                        return None
                    seg_bytes = rs.read(131072)
                    if len(seg_bytes) < 2048:
                        return None
                    seg_dt = max(time.time() - t_seg, 0.01)
                    kbps = (len(seg_bytes) / 1024.0) / seg_dt
                    ms = int((time.time() - t0) * 1000)
                    if ms > max_ms or kbps < min_kbps:
                        return None
            else:
                more = r.read(98304)
                total_bytes = len(head) + len(more)
                dt = max(time.time() - t0, 0.01)
                kbps = (total_bytes / 1024.0) / dt
                ms = int(dt * 1000)
                if total_bytes < 4096 or ms > max_ms or kbps < min_kbps:
                    return None

            out = dict(ch)
            out["_ms"] = ms
            return out
    except Exception:
        return None


def write_m3u(path: Path, channels: list[dict]) -> None:
    lines = ['#EXTM3U x-tvg-url="https://epg.112114.xyz/pp.xml"']
    for ch in channels:
        logo = f' tvg-logo="{ch["logo"]}"' if ch.get("logo") else ""
        lines.append(f'#EXTINF:-1{logo} group-title="{ch["group"]}",{ch["name"]}')
        lines.append(ch["url"])
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    dry_run = "--dry-run" in sys.argv
    fast_mode = "--fast" in sys.argv
    print("=== PrismCine Global & CN Live IPTV Discovery & Verification ===")

    # 1. 拉取国内央视/卫视 IPv4 极速基线
    cn_channels: list[dict] = []
    for u in CN_BASE_FEEDS:
        try:
            txt = http_get(u, timeout=12)
            parsed = parse_m3u(txt)
            if len(parsed) >= 50:
                cn_channels = parsed
                print(f"[CN Base] Loaded {len(cn_channels)} domestic channels from {u}")
                break
        except Exception as e:
            print(f"[CN Base] {u} failed: {e}", file=sys.stderr)

    if not cn_channels and LIVE_M3U.exists():
        cn_channels = [c for c in parse_m3u(LIVE_M3U.read_text(encoding="utf-8")) if c["group"] not in GROUP_CAP]
        print(f"[CN Base] Kept {len(cn_channels)} existing domestic channels")

    # 2. 搜集港澳台 + 全球直播候选
    global_candidates: list[dict] = []
    seen_urls: set[str] = {c["url"] for c in cn_channels}
    for seed in CURATED_HKMT_SEEDS:
        if seed["url"] not in seen_urls:
            seen_urls.add(seed["url"])
            global_candidates.append(dict(seed))

    def fetch_hkmt(spec: tuple[str, bool, int]) -> list[dict]:
        url, need_filter, limit = spec
        try:
            txt = http_get(url, timeout=10, max_bytes=3_000_000)
            chs = parse_m3u(txt)
            if need_filter:
                chs = [c for c in chs if HKMT_RE.search(f"{c['group']} {c['name']}")]
            for c in chs:
                c["group"] = "港澳台频道"
            hls = [c for c in chs if ".m3u8" in c["url"].lower()]
            others = [c for c in chs if ".m3u8" not in c["url"].lower()]
            return (hls + others)[:limit]
        except Exception as e:
            print(f"[HKMT Feed] {url} failed: {e}", file=sys.stderr)
            return []

    with concurrent.futures.ThreadPoolExecutor(max_workers=10) as ex:
        for batch in ex.map(fetch_hkmt, HKMT_FEEDS):
            for c in batch:
                if c["url"] not in seen_urls:
                    seen_urls.add(c["url"])
                    global_candidates.append(c)

    def fetch_global(spec: tuple[str, str, int]) -> list[dict]:
        grp, url, limit = spec
        try:
            txt = http_get(url, timeout=10)
            chs = parse_m3u(txt, override_group=grp)
            # 优先保留 .m3u8 HTTPS/HTTP 清晰流
            hls = [c for c in chs if ".m3u8" in c["url"].lower()]
            others = [c for c in chs if ".m3u8" not in c["url"].lower()]
            return (hls + others)[:limit]
        except Exception:
            return []

    with concurrent.futures.ThreadPoolExecutor(max_workers=10) as ex:
        for batch in ex.map(fetch_global, GLOBAL_FEEDS):
            for c in batch:
                if c["url"] not in seen_urls:
                    seen_urls.add(c["url"])
                    global_candidates.append(c)

    if not fast_mode:
        gh_m3us = discover_recent_github_iptv(days=180)
        print(f"[GitHub IPTV] Probing {len(gh_m3us)} recent repo M3U/TXT candidates")

        def fetch_gh_m3u(u: str) -> list[dict]:
            try:
                txt = http_get(u, timeout=6, max_bytes=1_500_000)
                if "#EXTM3U" not in txt and "#EXTINF" not in txt and ",http" not in txt:
                    return []
                parsed = parse_m3u(txt)
                # 优先提取港澳台频道进入「港澳台频道」，其余抽样补充海外精选
                hkmt = []
                other = []
                for c in parsed:
                    if HKMT_RE.search(f"{c['group']} {c['name']}"):
                        c["group"] = "港澳台频道"
                        hkmt.append(c)
                    else:
                        c["group"] = "欧美精选"
                        other.append(c)
                return hkmt[:45] + other[:10]
            except Exception:
                return []

        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
            for batch in ex.map(fetch_gh_m3u, gh_m3us):
                for c in batch:
                    if c["url"] not in seen_urls:
                        seen_urls.add(c["url"])
                        global_candidates.append(c)

    print(f"[Global Candidates] Total unique global streams to live-probe: {len(global_candidates)}")

    # 3. 并发真实验活全球频道（12 线程防止互相抢带宽导致误判慢速）
    live_global: list[dict] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
        for res in ex.map(probe_stream, global_candidates):
            if res:
                live_global.append(res)

    live_global.sort(key=lambda x: x["_ms"])

    # 按分组保留每台最多 3 条最快备用线路（支持 App 直播卡顿自动秒切容灾）
    curated_global: list[dict] = []
    group_unique_counts: dict[str, int] = {}
    name_line_counts: dict[str, int] = {}
    for ch in live_global:
        grp = ch["group"]
        cap = GROUP_CAP.get(grp, 25)
        norm_name = re.sub(r"\s+", "", ch["name"]).lower()
        existing_lines = name_line_counts.get(norm_name, 0)
        if existing_lines >= 3:
            continue
        if existing_lines == 0 and group_unique_counts.get(grp, 0) >= cap:
            continue
        if existing_lines == 0:
            group_unique_counts[grp] = group_unique_counts.get(grp, 0) + 1
        name_line_counts[norm_name] = existing_lines + 1
        curated_global.append(ch)

    print(f"[Global Verified] Live playable global streams: {len(curated_global)} (unique channels: {sum(group_unique_counts.values())})")
    for g, cnt in sorted(group_unique_counts.items()):
        print(f"  - {g}: {cnt} 台")

    # 4. 合并输出（防缩水：如果全球探活太少则保留旧 live_global.m3u）
    if len(curated_global) < 15 and LIVE_GLOBAL_M3U.exists():
        curated_global = parse_m3u(LIVE_GLOBAL_M3U.read_text(encoding="utf-8"))
        print(f"[Shrink Guard] Kept existing {len(curated_global)} global channels")

    merged_all = cn_channels + curated_global
    print(f"[Final Live M3U] Domestic={len(cn_channels)} + Global={len(curated_global)} => Total={len(merged_all)}")

    if dry_run:
        print("[Dry Run] Skipping file writes.")
        return 0

    hkmt_channels = [c for c in curated_global if c["group"] == "港澳台频道"]
    if len(hkmt_channels) < 10 and LIVE_HKMT_M3U.exists():
        hkmt_channels = parse_m3u(LIVE_HKMT_M3U.read_text(encoding="utf-8"))
        print(f"[Shrink Guard] Kept existing {len(hkmt_channels)} HK/MO/TW channels")

    write_m3u(LIVE_HKMT_M3U, hkmt_channels)
    write_m3u(LIVE_GLOBAL_M3U, curated_global)
    write_m3u(LIVE_M3U, merged_all)
    print(f"[Done] Wrote {LIVE_HKMT_M3U.name} ({len(hkmt_channels)}), {LIVE_GLOBAL_M3U.name} ({len(curated_global)}) and {LIVE_M3U.name} ({len(merged_all)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
