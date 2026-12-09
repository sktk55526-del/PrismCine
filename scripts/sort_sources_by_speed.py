#!/usr/bin/env python3
"""
PrismCine 云端统一全站二轮测速与按速度升序排序脚本
- 对 sources/cinedeck.json 里的全部片源（含 MacCMS 接口源 + Rust 网页爬虫独立站）并发执行 2 轮真实测速
  （第 1 轮预热 DNS/TLS，第 2 轮测真实稳定响应延迟，取两轮最优毫秒数）
- 严格按「可用优先 + 响应延迟从快到慢」重新排序，写回 sources/cinedeck.json 与 android/app/src/main/assets/cinedeck.json
"""

import concurrent.futures
import json
import re
import ssl
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCES_JSON = ROOT / "sources" / "cinedeck.json"
ASSETS_JSON = ROOT / "android" / "app" / "src" / "main" / "assets" / "cinedeck.json"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

UA = "CineDeck/0.1 (Android; Rust)"
SPAM_RE = re.compile(
    r"(q群|加群|试玩|体验新4k|正式版本|公众号|联系微信|获取更多免费资源|请加群|"
    r"lsbzy|yutu|bhziyuan|探花|嫖娼|丝袜|人妻|熟女|无码|有码|里番|伦理|三级|淫妻|绿帽|网曝|麻豆|糖心|国产传媒|日韩无码|日韩有码|巨乳|乱伦|3P|\b[A-Z]{2,6}-\d{3,4}\b)",
    re.IGNORECASE,
)
MAINSTREAM_CAT_RE = re.compile(
    r"(电影|动作片|喜剧片|爱情片|科幻片|恐怖片|剧情片|战争片|连续剧|国产剧|港台剧|欧美剧|日韩剧|电视剧|综艺|纪录片)"
)


def probe_api_site(api: str) -> int | None:
    if not api.startswith("http"):
        return None
    sep = "&" if "?" in api else "?"
    # 1) 校验 ac=list 分类是否干净、非广告试玩站
    try:
        req1 = urllib.request.Request(f"{api}{sep}ac=list&pg=1", headers={"User-Agent": UA})
        with urllib.request.urlopen(req1, timeout=7, context=SSL_CTX) as r1:
            if r1.status != 200:
                return None
            j1 = json.loads(r1.read(300_000).decode("utf-8", errors="ignore"))
            cls = j1.get("class") or []
            if len(cls) < 4:
                return None
            cls_names = [str(c.get("type_name", "")) for c in cls if isinstance(c, dict)]
            cls_text = " ".join(cls_names)
            if len(SPAM_RE.findall(cls_text)) >= 2 or SPAM_RE.search(api):
                return None
            if sum(1 for c in cls_names if MAINSTREAM_CAT_RE.search(c)) < 2:
                return None
    except Exception:
        return None

    # 2) 校验 ac=videolist&pg=1（App 真实拉片接口）能完整解析 JSON 且含真实 .m3u8/.mp4 流，同时测真实延迟
    t0 = time.time()
    try:
        req2 = urllib.request.Request(f"{api}{sep}ac=videolist&pg=1", headers={"User-Agent": UA})
        with urllib.request.urlopen(req2, timeout=8, context=SSL_CTX) as r2:
            if r2.status != 200:
                return None
            raw2 = r2.read(800_000).decode("utf-8", errors="ignore")
            ms = int((time.time() - t0) * 1000)
            j2 = json.loads(raw2)
            lst = j2.get("list") or []
            if len(lst) < 3:
                return None
            if not any((".m3u8" in str(x.get("vod_play_url", "")) or ".mp4" in str(x.get("vod_play_url", ""))) for x in lst[:10]):
                return None
            return ms
    except Exception:
        return None


def probe_web_site(url: str) -> int | None:
    if not url.startswith("http"):
        return None
    t0 = time.time()
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (Linux; Android 13) Chrome/124.0.0.0"})
        with urllib.request.urlopen(req, timeout=7, context=SSL_CTX) as r:
            if r.status != 200:
                return None
            data = r.read(65_536)
            ms = int((time.time() - t0) * 1000)
            return ms if len(data) > 1500 else None
    except Exception:
        return None


def benchmark_site(site: dict) -> tuple[dict, bool, int]:
    is_web = site.get("type") == 2 or isinstance(site.get("rule"), dict)
    if is_web:
        url = str(site.get("rule", {}).get("base_url", "")).strip()
        r1 = probe_web_site(url)
        r2 = probe_web_site(url)
        valid = [x for x in (r1, r2) if x is not None]
        return (site, True, min(valid)) if valid else (site, False, 999_999)
    api = str(site.get("api", "")).strip()
    ms = probe_api_site(api)
    return (site, True, ms) if ms is not None else (site, False, 999_999)


def main() -> int:
    if not SOURCES_JSON.exists():
        print("sources/cinedeck.json not found", file=sys.stderr)
        return 1

    pool = json.loads(SOURCES_JSON.read_text(encoding="utf-8-sig"))
    sites = pool.get("sites", [])
    print(f"=== PrismCine Cloud Speed Benchmark & Sort ({len(sites)} sites) ===")

    results: list[tuple[dict, bool, int]] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=24) as ex:
        for res in ex.map(benchmark_site, sites):
            results.append(res)

    # 严格按：可用优先 -> 延迟毫秒升序排序
    results.sort(key=lambda item: (0 if item[1] else 1, item[2]))

    healthy = [r for r in results if r[1]]
    failed = [r for r in results if not r[1]]
    print(f"[Result] Healthy={len(healthy)}/{len(results)} | Slow/Timeout={len(failed)}")
    print("[Top 15 Fastest Sources]")
    for idx, (s, _, ms) in enumerate(healthy[:15], 1):
        tag = "[Web]" if (s.get("type") == 2 or isinstance(s.get("rule"), dict)) else "[API]"
        print(f"  {idx:02d}. {tag} {s.get('name')} ({ms}ms)")

    # 淘汰所有残缺 JSON / 试玩广告 / 死链源，只保留真实验活通过的干净源（防缩水：至少保留 20 个）
    sorted_sites = [r[0] for r in healthy] if len(healthy) >= 20 else [r[0] for r in results]
    pool["sites"] = sorted_sites
    encoded = json.dumps(pool, ensure_ascii=False, indent=2) + "\n"
    SOURCES_JSON.write_text(encoded, encoding="utf-8")
    if ASSETS_JSON.parent.exists():
        ASSETS_JSON.write_text(encoded, encoding="utf-8")
    print(f"[Done] Saved speed-sorted {len(sorted_sites)} sites to cinedeck.json & assets/cinedeck.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
