#!/usr/bin/env python3
"""
PrismCine 每日全网 & GitHub 近半年活跃片源自动发现与测活脚本
- 使用 GitHub API 搜索近 180 天内有推送更新的 TVBox / MoonTV / LunaTV / LibreTV / 采集源仓库
- 同时扫描全网公开聚合订阅与现有上游池，提取标准 MacCMS JSON 接口 (api.php/provide/vod)
- 严格过滤成人/伦理/违规源、域名去重、并发真实验活（校验 JSON + 分类 + 片单 + 延迟）
- 合并维护 sources/cinedeck.json 与 android/app/src/main/assets/cinedeck.json（带防缩水护栏）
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
SOURCES_JSON = ROOT / "sources" / "cinedeck.json"
ASSETS_JSON = ROOT / "android" / "app" / "src" / "main" / "assets" / "cinedeck.json"
UPSTREAM_TXT = ROOT / "sources" / "upstream.txt"
DISCOVERED_TXT = ROOT / "sources" / "discovered_upstreams.txt"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) PrismCine-Discovery/1.0"
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()

NSFW_RE = re.compile(
    r"(色|伦理|福利|成人|18禁|黄色|涩|萝莉|丝袜|少妇|无码|有码|里番|写真|三级|擦边|两性|"
    r"探花|嫖娼|人妻|熟女|制服|巨乳|爆乳|美乳|嫩模|乱伦|淫妻|绿帽|网曝|中文字幕|日韩无码|日韩有码|3P|群P|女优|空姐|学生妹|"
    r"lsbzy|yutu|bhziyuan|madou|caoliu|91porn|sebo|huangse|avzy|ddzy|lebo|"
    r"porn|xxx|18\+|sex|adult|hentai|jav|麻豆|糖心|杏吧|香蕉|草榴|丝瓜|榴莲|蜜桃|老鸭|色猫|色虎|森林|奥斯卡|乐播|美少女|精品成人|大象|辣椒|百万|番号|偷拍|自拍|国产传媒|"
    r"\b[A-Z]{2,6}-\d{3,4}\b|FC2-PPV|"
    r"q群|加群|试玩|体验新4k|正式版本|获取更多免费资源)",
    re.IGNORECASE,
)

MAINSTREAM_CAT_RE = re.compile(
    r"(电影|动作片|喜剧片|爱情片|科幻片|恐怖片|剧情片|战争片|连续剧|国产剧|港台剧|欧美剧|日韩剧|电视剧|综艺|纪录片)"
)
GENERIC_PLAY_FROM = {
    "", "m3u8", "mp4", "hls", "ckplayer", "dplayer", "h5", "yun", "vip", "play",
    "zuidall", "default", "line1", "line2", "hd", "sd", "4k", "1080p",
}

# 全网公开聚合订阅入口（定期补充）
WEB_PUBLIC_FEEDS = [
    "https://raw.githubusercontent.com/hafrey1/LunaTV-config/main/jingjian.json",
    "https://raw.githubusercontent.com/smallmain/moontv-aggr-config/main/full.json",
    "https://raw.githubusercontent.com/DaLongZhuaZi/moontv-config/main/config.json",
    "https://raw.githubusercontent.com/gxnas/666zmy-MoonTV-config/main/jingjian.json",
    "https://raw.githubusercontent.com/DreamEditor/wang-tv-subs/main/tvbox-full.json",
    "https://raw.githubusercontent.com/YYDS678/uzVideo/main/video_sources_default.json",
    "https://raw.githubusercontent.com/fangkuia/XPTV/main/all.json",
    "https://raw.githubusercontent.com/2hacc/Video/main/zy.json",
    "https://raw.githubusercontent.com/cms-player/vod-source/main/source.json",
]

# GitHub 近半年活跃仓库搜索关键词
GITHUB_QUERIES = [
    "moontv config",
    "lunatv config",
    "libretv tvbox",
    "tvbox 采集源",
    "tvbox-sub",
    "api.php/provide/vod",
]

COMMON_JSON_FILES = [
    "config.json",
    "jingjian.json",
    "full.json",
    "tvbox.json",
    "box.json",
    "merged.json",
    "sources.json",
    "zy.json",
    "ZY.json",
    "sub.json",
    "subs.json",
    "all.json",
    "vod.json",
]

VOD_API_RE = re.compile(r"https?://[A-Za-z0-9._:/-]*api\.php/provide/vod(?:/at/json/?|/?)", re.IGNORECASE)


def http_get(url: str, timeout: int = 8, github_api: bool = False, max_bytes: int = 1_500_000) -> str:
    headers = {"User-Agent": UA}
    if github_api:
        headers["Accept"] = "application/vnd.github+json"
        if GITHUB_TOKEN:
            headers["Authorization"] = f"Bearer {GITHUB_TOKEN}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        return resp.read(max_bytes).decode("utf-8", errors="ignore")


def discover_github_recent_repos(days: int = 180) -> list[str]:
    """搜索 GitHub 近半年内有推送更新的影视源仓库，并定位里面的 JSON 配置文件直链。"""
    cutoff = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=days)).strftime("%Y-%m-%d")
    found_repos: dict[str, str] = {}

    for kw in GITHUB_QUERIES:
        q = urllib.parse.quote(f"{kw} pushed:>={cutoff}")
        url = f"https://api.github.com/search/repositories?q={q}&sort=updated&order=desc&per_page=10"
        try:
            data = json.loads(http_get(url, timeout=10, github_api=True))
            for item in data.get("items", []):
                full_name = item.get("full_name", "")
                branch = item.get("default_branch", "main")
                desc = f"{full_name} {item.get('description') or ''}"
                if not full_name or NSFW_RE.search(desc):
                    continue
                if full_name.lower() == "sktk55526-del/prismcine":
                    continue
                found_repos[full_name] = branch
        except Exception as e:
            print(f"[GitHub Search] query '{kw}' skipped: {e}", file=sys.stderr)
        time.sleep(0.4)

    print(f"[Discovery] Found {len(found_repos)} active GitHub repos pushed since {cutoff}")

    raw_urls: list[str] = []

    def inspect_repo(item: tuple[str, str]) -> list[str]:
        full_name, branch = item
        urls = []
        try:
            tree_url = f"https://api.github.com/repos/{full_name}/contents"
            entries = json.loads(http_get(tree_url, timeout=8, github_api=True))
            if isinstance(entries, list):
                for ent in entries:
                    name = ent.get("name", "")
                    dl = ent.get("download_url")
                    if dl and name.lower().endswith(".json") and (
                        name in COMMON_JSON_FILES or any(k in name.lower() for k in ("tv", "vod", "moon", "luna", "box", "source", "sub", "config", "zy"))
                    ):
                        urls.append(dl)
        except Exception:
            # 无 Token 触发限流时，直接探测最常见文件名
            for fn in ("config.json", "jingjian.json", "tvbox.json", "box.json"):
                urls.append(f"https://raw.githubusercontent.com/{full_name}/{branch}/{fn}")
        return urls

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for res in ex.map(inspect_repo, list(found_repos.items())[:35]):
            raw_urls.extend(res)

    return sorted(set(raw_urls))


def extract_sites_from_text(raw_text: str) -> list[dict]:
    """从任意 TVBox / MoonTV / LunaTV / 纯文本里提取候选 MacCMS VOD 站点。"""
    candidates: list[dict] = []
    # 1) 优先尝试结构化 JSON 解析
    try:
        cleaned = re.sub(r"^\s*//.*$", "", raw_text, flags=re.MULTILINE)
        obj = json.loads(cleaned)
        if isinstance(obj, dict):
            # LunaTV / MoonTV: api_site: { key: { name, api } }
            api_site = obj.get("api_site")
            if isinstance(api_site, dict):
                for k, v in api_site.items():
                    if isinstance(v, dict) and isinstance(v.get("api"), str):
                        candidates.append({
                            "key": str(k),
                            "name": str(v.get("name") or k).strip(),
                            "api": v["api"].strip(),
                        })
            # TVBox / PrismCine: sites: [ { key, name, api } ]
            sites = obj.get("sites")
            if isinstance(sites, list):
                for s in sites:
                    if isinstance(s, dict) and isinstance(s.get("api"), str) and s["api"].startswith("http"):
                        candidates.append({
                            "key": str(s.get("key") or "").strip(),
                            "name": str(s.get("name") or s.get("key") or "高清源").strip(),
                            "api": s["api"].strip(),
                        })
            # 某些聚合列表直接放在 data / list
            for field in ("data", "list", "sources"):
                arr = obj.get(field)
                if isinstance(arr, list):
                    for s in arr:
                        if isinstance(s, dict):
                            api_val = s.get("api") or s.get("url") or ""
                            if isinstance(api_val, str) and "api.php/provide/vod" in api_val:
                                candidates.append({
                                    "key": str(s.get("key") or "").strip(),
                                    "name": str(s.get("name") or "高清源").strip(),
                                    "api": api_val.strip(),
                                })
    except Exception:
        pass

    # 2) 兜底正则扫描裸露的 api.php/provide/vod 链接
    for m in VOD_API_RE.findall(raw_text):
        u = m.rstrip("/").strip()
        host = urllib.parse.urlparse(u).netloc.lower()
        if host:
            parts = [p for p in host.split(".") if p]
            label = parts[1] if len(parts) >= 2 and parts[0] in ("www", "api", "caiji", "cj", "zy", "vod") else parts[0]
            candidates.append({
                "key": re.sub(r"[^a-z0-9]+", "_", host).strip("_")[:24],
                "name": label.upper() + "资源",
                "api": u,
            })

    return candidates


def probe_vod_site(site: dict) -> dict | None:
    """真实验活：必须返回 HTTP 200、合法 JSON、非空片单、有分类、且非成人违规源。"""
    api = site.get("api", "").strip()
    name = site.get("name", "").strip()
    if not api.startswith("http") or "api.php/provide/vod" not in api.lower():
        return None
    if NSFW_RE.search(f"{name} {api}"):
        return None

    sep = "&" if "?" in api else "?"
    probe_url = f"{api}{sep}ac=list&pg=1"
    t0 = time.time()
    try:
        raw = http_get(probe_url, timeout=7, max_bytes=250_000)
        ms = int((time.time() - t0) * 1000)
        j = json.loads(raw)
        lst = j.get("list") or []
        cls = j.get("class") or []
        if not isinstance(lst, list) or len(lst) < 3 or not isinstance(cls, list) or len(cls) < 2:
            return None
        # 严格拦截成人/违规站；主流影视大站（>= 8 个主流影视分类且不良旧分类 <= 3 个、占比 < 12%）
        # 由 rust-core 运行期儿童锁自动隐藏旧分类，允许安全进入候选池
        cls_names = [str(c.get("type_name", "")) for c in cls if isinstance(c, dict)]
        cls_text = " ".join(cls_names)
        bad_cls_cnt = len(NSFW_RE.findall(cls_text))
        mainstream_cnt = sum(1 for c in cls_names if MAINSTREAM_CAT_RE.search(c))
        if mainstream_cnt < 2:
            return None
        if bad_cls_cnt >= 4 or (bad_cls_cnt >= 2 and (mainstream_cnt < 8 or bad_cls_cnt / max(len(cls_names), 1) >= 0.12)):
            return None
        sample_titles = " ".join(str(x.get("vod_name", "")) + " " + str(x.get("type_name", "")) for x in lst[:15])
        if len(NSFW_RE.findall(sample_titles)) >= 3:
            return None
        host = urllib.parse.urlparse(api).netloc.lower()
        key = site.get("key") or re.sub(r"[^a-z0-9]+", "_", host).strip("_")[:24]
        clean_name = re.sub(r"^[^\w\u4e00-\u9fff]+", "", name).replace("┃", "").strip() or name
        play_froms: set[str] = set()
        titles: set[str] = set()
        for x in lst[:12]:
            if not isinstance(x, dict):
                continue
            nt = re.sub(r"[\s\-_·:：,，。!！?？()（）\[\]【】《》]+", "", str(x.get("vod_name", "")).strip().lower())
            if nt:
                titles.add(nt)
            for tok in str(x.get("vod_play_from", "")).split("$$$"):
                tc = tok.strip().lower()
                if tc and tc not in GENERIC_PLAY_FROM and len(tc) >= 3:
                    play_froms.add(tc)
        return {
            "key": key,
            "name": clean_name if len(clean_name) <= 16 else clean_name[:16],
            "type": 1,
            "api": api,
            "searchable": 1,
            "quickSearch": 1,
            "filterable": 1,
            "_ms": ms,
            "_host": host,
            "_play_froms": play_froms,
            "_titles": titles,
        }
    except Exception:
        return None


def main() -> int:
    dry_run = "--dry-run" in sys.argv
    print("=== PrismCine Daily GitHub (6-month) & Web Source Discovery ===")

    # 1. 加载现有已验证片源池（保底基线）
    existing_sites = []
    if SOURCES_JSON.exists():
        existing_sites = json.loads(SOURCES_JSON.read_text(encoding="utf-8-sig")).get("sites", [])
    print(f"[Baseline] Existing verified sites: {len(existing_sites)}")

    # 2. 搜集所有上游订阅 URL（静态 upstream.txt + 全网公开源 + GitHub 近半年活跃仓）
    upstream_urls: list[str] = list(WEB_PUBLIC_FEEDS)
    if UPSTREAM_TXT.exists():
        for line in UPSTREAM_TXT.read_text(encoding="utf-8").splitlines():
            s = line.strip()
            if s.startswith("http"):
                upstream_urls.append(s)

    gh_urls = discover_github_recent_repos(days=180)
    print(f"[Discovery] Candidate JSON URLs from recent GitHub repos: {len(gh_urls)}")
    all_feed_urls = sorted(set(upstream_urls + gh_urls))

    # 3. 并发拉取所有上游 JSON，汇总去重候选 VOD 站点
    raw_candidates: list[dict] = list(existing_sites)
    working_gh_feeds: list[str] = []

    def fetch_feed(u: str) -> tuple[str, list[dict]]:
        try:
            txt = http_get(u, timeout=8, max_bytes=1_500_000)
            extracted = extract_sites_from_text(txt)
            return u, extracted
        except Exception:
            return u, []

    with concurrent.futures.ThreadPoolExecutor(max_workers=16) as ex:
        for u, extracted in ex.map(fetch_feed, all_feed_urls):
            if extracted:
                raw_candidates.extend(extracted)
                if u in gh_urls:
                    working_gh_feeds.append(u)

    # 按域名去重候选（优先保留有更干净中文名的条目）
    by_host: dict[str, dict] = {}
    for c in raw_candidates:
        api = c.get("api", "").strip()
        if not api.startswith("http") or "api.php/provide/vod" not in api.lower():
            continue
        if NSFW_RE.search(f"{c.get('name', '')} {api}"):
            continue
        host = urllib.parse.urlparse(api).netloc.lower()
        if not host:
            continue
        if host not in by_host:
            by_host[host] = c
        else:
            # 如果已有名字是纯域名拼接，而新名字含中文，替换为中文名
            old_name = by_host[host].get("name", "")
            new_name = c.get("name", "")
            if not re.search(r"[\u4e00-\u9fff]", old_name) and re.search(r"[\u4e00-\u9fff]", new_name):
                by_host[host] = c

    print(f"[Candidates] Unique clean VOD hosts to live-probe: {len(by_host)}")

    # 4. 并发真实验活所有候选站
    verified: list[dict] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as ex:
        for res in ex.map(probe_vod_site, list(by_host.values())):
            if res:
                verified.append(res)

    verified.sort(key=lambda x: x["_ms"])
    print(f"[Verified] Live & clean VOD sources: {len(verified)} (working new GitHub feeds: {len(working_gh_feeds)})")

    # 5. 防缩水护栏：如果本轮海外 Runner 探测结果 < 25，与旧池合并保底；否则取最快 Top 50
    existing_hosts = {urllib.parse.urlparse(s.get("api", "")).netloc.lower() for s in existing_sites}
    new_hosts = [v for v in verified if v["_host"] not in existing_hosts]
    print(f"[New Finds] Brand-new live hosts discovered today: {len(new_hosts)}")
    for nf in new_hosts[:15]:
        print(f"  + {nf['name']} ({nf['_ms']}ms) -> {nf['api']}")

    final_sites: list[dict] = []
    seen_hosts: set[str] = set()
    # 同一个采集站马甲镜像在发现阶段最多保留 2 个最快备选，交给 sort_sources_by_speed.py 做实测画质决胜
    farm_clusters: list[tuple[set[str], set[str], int]] = []
    for v in verified:
        if len(final_sites) >= 80:
            break
        h = v["_host"]
        if h in seen_hosts:
            continue
        pfs = v.get("_play_froms") or set()
        tits = v.get("_titles") or set()
        matched_idx = -1
        for idx, (c_pfs, c_tits, cnt) in enumerate(farm_clusters):
            same_pf = bool(pfs and c_pfs and (pfs & c_pfs))
            same_titles = False
            if not same_pf and len(tits) >= 5 and len(c_tits) >= 5:
                union = len(tits | c_tits)
                if union > 0 and len(tits & c_tits) / union >= 0.65:
                    same_titles = True
            if same_pf or same_titles:
                matched_idx = idx
                break
        if matched_idx >= 0:
            c_pfs, c_tits, cnt = farm_clusters[matched_idx]
            if cnt >= 2:
                continue
            farm_clusters[matched_idx] = (c_pfs | pfs, c_tits, cnt + 1)
        else:
            farm_clusters.append((set(pfs), set(tits), 1))

        seen_hosts.add(h)
        final_sites.append({k: val for k, val in v.items() if not k.startswith("_")})

    if len(final_sites) < 35:
        for s in existing_sites:
            if s.get("type") == 2 or isinstance(s.get("rule"), dict) or str(s.get("api", "")).startswith("webrule://"):
                continue
            h = urllib.parse.urlparse(s.get("api", "")).netloc.lower()
            if h and h not in seen_hosts:
                seen_hosts.add(h)
                final_sites.append(s)

    # 保留已通过实测的原生 Rust 网页规则源（type: 2），避免每日 API 巡检误删
    preserved_web = [
        s for s in existing_sites
        if s.get("type") == 2 or isinstance(s.get("rule"), dict) or str(s.get("api", "")).startswith("webrule://")
    ]
    if preserved_web:
        final_sites.extend(preserved_web)

    print(f"[Final Pool] Total sites ready: {len(final_sites)} ({len(final_sites) - len(preserved_web)} API + {len(preserved_web)} Web)")
    if dry_run:
        print("[Dry Run] Skipping file writes.")
        return 0

    payload = {
        "spider": "",
        "wallpaper": "",
        "sites": final_sites,
    }
    encoded = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    SOURCES_JSON.write_text(encoded, encoding="utf-8")
    if ASSETS_JSON.parent.exists():
        ASSETS_JSON.write_text(encoded, encoding="utf-8")

    if working_gh_feeds:
        header = (
            f"# 自动发现的近半年活跃 GitHub 片源订阅（更新于 {datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%d %H:%M UTC')}）\n"
        )
        DISCOVERED_TXT.write_text(header + "\n".join(sorted(set(working_gh_feeds))) + "\n", encoding="utf-8")

    print("[Done] Updated sources/cinedeck.json, assets/cinedeck.json & sources/discovered_upstreams.txt")
    return 0


if __name__ == "__main__":
    sys.exit(main())
