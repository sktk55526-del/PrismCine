#!/usr/bin/env python3
"""
PrismCine 云端统一全站二轮测速与按速度升序排序脚本
- 对 sources/cinedeck.json 里的全部片源（含 MacCMS 接口源 + Rust 网页爬虫独立站）并发执行 2 轮真实测速
  （第 1 轮预热 DNS/TLS，第 2 轮测真实稳定响应延迟，取两轮最优毫秒数）
- 严格按「可用优先 + 响应延迟从快到慢」重新排序，写回 sources/cinedeck.json 与 android/app/src/main/assets/cinedeck.json
"""

import concurrent.futures
import json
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

UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"


def target_url_for_site(site: dict) -> str:
    rule = site.get("rule")
    if isinstance(rule, dict) and rule.get("base_url"):
        return str(rule["base_url"]).strip()
    api = str(site.get("api", "")).strip()
    if not api:
        return ""
    sep = "&" if "?" in api else "?"
    return f"{api}{sep}ac=list&pg=1"


def probe_once(url: str, is_web: bool) -> int | None:
    if not url.startswith("http"):
        return None
    t0 = time.time()
    try:
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=7, context=SSL_CTX) as r:
            if r.status != 200:
                return None
            data = r.read(65_536)
            ms = int((time.time() - t0) * 1000)
            if is_web:
                return ms if len(data) > 500 else None
            txt = data.decode("utf-8", errors="ignore")
            if '"list"' in txt or '"class"' in txt:
                return ms
            return None
    except Exception:
        return None


def benchmark_site(site: dict) -> tuple[dict, bool, int]:
    is_web = site.get("type") == 2 or isinstance(site.get("rule"), dict)
    url = target_url_for_site(site)
    # 跑 2 轮：第 1 轮预热 DNS/TLS，第 2 轮测真实稳定响应，取最优值
    r1 = probe_once(url, is_web)
    r2 = probe_once(url, is_web)
    valid = [x for x in (r1, r2) if x is not None]
    if valid:
        return (site, True, min(valid))
    return (site, False, 999_999)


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

    sorted_sites = [r[0] for r in results]
    pool["sites"] = sorted_sites
    encoded = json.dumps(pool, ensure_ascii=False, indent=2) + "\n"
    SOURCES_JSON.write_text(encoded, encoding="utf-8")
    if ASSETS_JSON.parent.exists():
        ASSETS_JSON.write_text(encoded, encoding="utf-8")
    print(f"[Done] Saved speed-sorted {len(sorted_sites)} sites to cinedeck.json & assets/cinedeck.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
