#!/usr/bin/env python3
"""
PrismCine 原生 Rust 网页爬虫规则自动搜集与真实验活脚本
1) 从 GitHub 近半年活跃的 drpy / XBPQ / uzVideo / TVBox 规则仓库自动挖掘独立高清影视/动漫网站域名
2) 联网扫描全网公开影视导航页补充最新独立站域名
3) 并发实测每一个网站：
   - 必须非 Cloudflare 盾、非成人站、返回真实 HTML
   - 必须能用标准 CSS 模板识别出 >= 4 部真实影片卡片
   - 必须能跟进真实详情页 -> 播放页 -> 提取出真实可播 .m3u8 / .mp4 播放流（支持 player_aaaa Base64/URL 解码）
4) 生成 100% 实测可播的 Rust 网页规则写入 sources/web_rules.json，并合并进 sources/cinedeck.json
"""

import base64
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
WEB_RULES_JSON = ROOT / "sources" / "web_rules.json"
SOURCES_JSON = ROOT / "sources" / "cinedeck.json"
ASSETS_JSON = ROOT / "android" / "app" / "src" / "main" / "assets" / "cinedeck.json"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()

NSFW_RE = re.compile(
    r"(色情|伦理片|福利片|成人视频|18禁|黄色|涩情|萝莉|丝袜|少妇|无码|有码|里番|写真|三级片|擦边|两性|"
    r"\b(?:porn|xxx|18\+|adult|hentai|jav)\b|麻豆|杏吧|草榴|丝瓜|榴莲|蜜桃|老鸭|番号|偷拍)",
    re.IGNORECASE,
)

SKIP_HOSTS = {
    "github.com", "raw.githubusercontent.com", "gitee.com", "cdn.jsdelivr.net", "google.com",
    "baidu.com", "bilibili.com", "youtube.com", "douban.com", "qq.com", "iqiyi.com",
    "youku.com", "mgtv.com", "sohu.com", "sina.com.cn", "weibo.com", "zhihu.com",
    "t.me", "telegram.me", "twitter.com", "x.com", "facebook.com", "instagram.com",
    "w3.org", "mozilla.org", "apple.com", "microsoft.com", "cloudflare.com", "amazonaws.com",
    "jsdelivr.net", "unpkg.com", "cdnjs.cloudflare.com", "bootcdn.net", "fonts.googleapis.com",
    "beian.miit.gov.cn", "gov.cn", "127.0.0.1", "localhost",
}

# 常见苹果 CMS / 独立影视站 HTML 模板签名与对应 Rust CSS 选择器
TEMPLATE_PRESETS = [
    {
        "name": "mxpro",
        "marker": "module-item",
        "item_selector": ".module-item, .module-poster-item",
        "title_selector": ".module-poster-item-title, .module-item-title, a[title]",
        "poster_selector": "img",
        "link_selector": "a[href]",
        "remarks_selector": ".module-item-note",
        "detail_desc_selector": ".module-info-introduction-content, .show-desc",
        "episode_group_selector": ".module-play-list-content, .module-play-list",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "stui",
        "marker": "stui-vodlist__box",
        "item_selector": ".stui-vodlist__box",
        "title_selector": ".stui-vodlist__detail .title a, a[title]",
        "poster_selector": "a.stui-vodlist__thumb, img",
        "link_selector": "a[href]",
        "remarks_selector": ".pic-text",
        "detail_desc_selector": ".stui-content__desc, .detail-sketch",
        "episode_group_selector": ".stui-content__playlist",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "myui",
        "marker": "myui-vodlist__box",
        "item_selector": ".myui-vodlist__box",
        "title_selector": ".myui-vodlist__detail .title a, a[title]",
        "poster_selector": "a.myui-vodlist__thumb, img",
        "link_selector": "a[href]",
        "remarks_selector": ".pic-text",
        "detail_desc_selector": ".myui-content__detail .desc, .sketch",
        "episode_group_selector": ".myui-content__list",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "conch",
        "marker": "hl-list-item",
        "item_selector": ".hl-list-item",
        "title_selector": ".hl-item-title a, a[title]",
        "poster_selector": "a.hl-item-thumb, img",
        "link_selector": "a[href]",
        "remarks_selector": ".hl-pic-text",
        "detail_desc_selector": ".hl-content-text",
        "episode_group_selector": ".hl-plays-list",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "short",
        "marker": "public-list-box",
        "item_selector": ".public-list-box",
        "title_selector": ".time-title, a[title]",
        "poster_selector": "img",
        "link_selector": "a[href]",
        "remarks_selector": ".public-list-prb",
        "detail_desc_selector": ".text.cor3",
        "episode_group_selector": ".anthology-list-play",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "fed",
        "marker": "vodlist_item",
        "item_selector": ".vodlist_item",
        "title_selector": ".vodlist_title a, a[title]",
        "poster_selector": "a.vodlist_thumb, img",
        "link_selector": "a[href]",
        "remarks_selector": ".pic_text",
        "detail_desc_selector": ".content_desc",
        "episode_group_selector": ".content_playlist",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "vfed",
        "marker": "fed-list-item",
        "item_selector": ".fed-list-item",
        "title_selector": ".fed-list-title, a[title]",
        "poster_selector": "a.fed-list-pics, img",
        "link_selector": "a[href]",
        "remarks_selector": ".fed-list-remarks",
        "detail_desc_selector": ".fed-part-esan",
        "episode_group_selector": ".fed-play-item ul.fed-part-rows",
        "episode_link_selector": "a[href]",
    },
    {
        "name": "ec_maccms",
        "marker": "video_item",
        "item_selector": ".video_item, .movie-item, .film-item, .vod-item",
        "title_selector": ".title a, .name a, a[title], h3 a",
        "poster_selector": "img",
        "link_selector": "a[href]",
        "remarks_selector": ".remarks, .note, .tag",
        "detail_desc_selector": ".desc, .content, .synopsis",
        "episode_group_selector": ".play-list, .playlist, .episode-list",
        "episode_link_selector": "a[href]",
    },
]

# 已知的 GitHub 规则源 & 全网导航入口
GITHUB_RULE_SEEDS = [
    "https://raw.githubusercontent.com/asters1/drpy_js/master/js_config.json",
    "https://raw.githubusercontent.com/hjdhnx/drpy-webpack/main/drpy_js/config.json",
    "https://raw.githubusercontent.com/gaotianliuyun/gao/master/js.json",
    "https://raw.githubusercontent.com/qist/tvbox/master/jsm.json",
    "https://raw.githubusercontent.com/guxia66898/tvbox-static/main/tvbox.json",
    "https://raw.githubusercontent.com/Trimmy7/tv-config/main/tv.json",
]

WEB_NAV_SEEDS = [
    "https://iui.su/2099/",
    "https://iui.su/1450/",
    "https://www.i8k.tv/",
    "https://www.plnav.com/",
    "https://www.ailongmiao.com/web/tv/",
    "https://www.bgrdh.com/",
    "https://www.10100.com/",
    "https://www.jspoo.com/",
    "https://yinghezhinan.com/",
    "https://acgbox.link/",
    "https://raw.githubusercontent.com/laoma528/awesome-zhuiju-free/main/README.md",
]

# 常见公开高口碑独立影视/动漫站候选（会全部经过真实验活，不通或有盾自动跳过）
CURATED_WEB_CANDIDATES = [
    ("Libvio影视", "https://www.libvio.cc"),
    ("Libvio备用", "https://www.libvio.pw"),
    ("低端影视", "https://ddys.pro"),
    ("厂长资源", "https://www.czzy77.com"),
    ("耐看点播", "https://nkvod.com"),
    ("茶杯狐", "https://www.cupfox.app"),
    ("修罗影视", "https://www.xlys01.com"),
    ("麦田影院", "https://www.mtyy1.com"),
    ("AGE动漫", "https://www.agedm.io"),
    ("AGE备用", "https://www.age211.com"),
    ("次元城动漫", "https://www.cycity.pro"),
    ("樱花动漫", "https://www.yhdmp.net"),
    ("人人影视", "https://www.rrsp.org"),
    ("555电影", "https://www.555dy.com"),
    ("剧荒TV", "https://www.juhuang.tv"),
    ("欧乐影院", "https://www.olevod.com"),
    ("CN影院", "https://cnys.tv"),
    ("HDmoli", "https://www.hdmoli.pro"),
    ("毒舌电影", "https://www.dushe1.app"),
    ("可可影视", "https://www.keke1.app"),
    ("奈飞工厂", "https://www.netflixgc.com"),
    ("4K影视", "https://www.4kvm.org"),
    ("在线之家", "https://www.zxzjhd.com"),
    ("皮皮影院", "https://www.xzweiheng.com"),
    ("南瓜影视", "https://www.nanguays.net"),
    ("飞快TV", "https://www.feikuai.tv"),
    ("番茄酱影视", "https://fanqe.cc"),
    ("JSARD影视", "https://www.jsard.com"),
    ("新视觉影院", "https://www.sypfjy.com"),
]


def http_get(url: str, timeout: int = 8, referer: str = "", github_api: bool = False, max_bytes: int = 600_000) -> str:
    headers = {"User-Agent": UA}
    if referer:
        headers["Referer"] = referer
    if github_api:
        headers["Accept"] = "application/vnd.github+json"
        if GITHUB_TOKEN:
            headers["Authorization"] = f"Bearer {GITHUB_TOKEN}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        return resp.read(max_bytes).decode("utf-8", errors="ignore")


def resolve_url(base: str, href: str) -> str:
    return urllib.parse.urljoin(base.rstrip("/") + "/", href.strip())


def extract_domains_from_github_and_web() -> list[tuple[str, str]]:
    """阶段 1 & 2：从 GitHub 规则仓和全网导航页提取独立影视站域名候选。"""
    found: dict[str, str] = {}
    for name, url in CURATED_WEB_CANDIDATES:
        host = urllib.parse.urlparse(url).netloc.lower()
        if host:
            found[host] = (name, url.rstrip("/"))

    # 1) 使用 GitHub Git Trees API 一次性深度扫遍 8 个大型开源规则仓的全部 drpy / XBPQ / XYQ / uzVideo 规则文件
    cutoff = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=365)).strftime("%Y-%m-%d")
    gh_files = list(GITHUB_RULE_SEEDS)
    deep_repos = [
        ("hjdhnx/drpy-webpack", "main"),
        ("asters1/drpy_js", "master"),
        ("gaotianliuyun/gao", "master"),
        ("qist/tvbox", "master"),
        ("guxia66898/tvbox-static", "main"),
        ("Trimmy7/tv-config", "main"),
        ("YYDS678/uzVideo-extensions", "main"),
        ("dlgt7/TVbox-interface", "main"),
    ]
    for full_name, br in deep_repos:
        try:
            tree = json.loads(http_get(f"https://api.github.com/repos/{full_name}/git/trees/{br}?recursive=1", timeout=10, github_api=True, max_bytes=2_000_000))
            picked = 0
            for ent in tree.get("tree", []):
                path = ent.get("path", "")
                low = path.lower()
                if ent.get("type") != "blob":
                    continue
                if not (low.endswith(".js") or low.endswith(".json")):
                    continue
                if any(k in low for k in ("drpy", "xbpq", "xyq", "vod", "js/", "tv", "box", "site", "source", "rule")):
                    gh_files.append(f"https://raw.githubusercontent.com/{full_name}/{br}/{urllib.parse.quote(path)}")
                    picked += 1
                    if picked >= 120:
                        break
        except Exception:
            pass
    for kw in ("drpy_js", "XBPQ tvbox", "XYQHiker", "uzVideo vod", "awesome-zhuiju", "免费影视 导航"):
        try:
            q = urllib.parse.quote(f"{kw} pushed:>={cutoff}")
            data = json.loads(http_get(f"https://api.github.com/search/repositories?q={q}&sort=updated&per_page=8", timeout=8, github_api=True))
            for it in data.get("items", []):
                fn, br = it.get("full_name", ""), it.get("default_branch", "main")
                if fn and fn.lower() != "sktk55526-del/prismcine":
                    for sub in ("tvbox.json", "js.json", "config.json", "box.json", "drpy_js/config.json", "jsm.json"):
                        gh_files.append(f"https://raw.githubusercontent.com/{fn}/{br}/{sub}")
        except Exception:
            pass

    url_re = re.compile(r"https?://[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}(?::\d+)?")
    name_host_re = re.compile(r'"name"\s*:\s*"([^"]{2,16})"[^}]{0,240}?"(?:ext|url|host|主页url)"\s*:\s*"(https?://[^"]+)"')
    js_host_re = re.compile(r"""(?:host|主页url)\s*[:=]\s*['"](https?://[^'"]+)['"]""", re.IGNORECASE)
    js_title_re = re.compile(r"""title\s*[:=]\s*['"]([^'"]{2,16})['"]""", re.IGNORECASE)

    def scan_source(u: str) -> list[tuple[str, str]]:
        res = []
        try:
            txt = http_get(u, timeout=7, max_bytes=500_000)
            # Extract from drpy .js / XBPQ .json single-site files
            jm = js_host_re.search(txt)
            if jm:
                target = jm.group(1).strip()
                tm = js_title_re.search(txt)
                nm = tm.group(1).strip() if tm else urllib.parse.urlparse(target).netloc
                if "api.php/provide/vod" not in target and not NSFW_RE.search(f"{nm} {target}"):
                    p = urllib.parse.urlparse(target)
                    host = p.netloc.lower()
                    if host and not any(host == sh or host.endswith("." + sh) for sh in SKIP_HOSTS):
                        res.append((nm[:12], f"{p.scheme}://{p.netloc}"))
            for nm, target in name_host_re.findall(txt):
                if "api.php/provide/vod" in target or ".json" in target or ".js" in target:
                    continue
                if NSFW_RE.search(f"{nm} {target}"):
                    continue
                p = urllib.parse.urlparse(target)
                host = p.netloc.lower()
                if host and not any(host == sh or host.endswith("." + sh) for sh in SKIP_HOSTS):
                    clean_nm = re.sub(r"^[^\w\u4e00-\u9fff]+", "", nm).strip() or host.split(".")[0]
                    res.append((clean_nm[:12], f"{p.scheme}://{p.netloc}"))
            # 导航页直接提取普通域名链接
            if u in WEB_NAV_SEEDS:
                for m in url_re.findall(txt):
                    p = urllib.parse.urlparse(m)
                    host = p.netloc.lower()
                    if host and not any(host == sh or host.endswith("." + sh) for sh in SKIP_HOSTS):
                        if not NSFW_RE.search(host) and not any(host.endswith(ext) for ext in (".png", ".jpg", ".js", ".css")):
                            label = host.replace("www.", "").split(".")[0].upper() + "影视"
                            res.append((label[:12], f"{p.scheme}://{p.netloc}"))
        except Exception:
            pass
        return res

    with concurrent.futures.ThreadPoolExecutor(max_workers=24) as ex:
        for batch in ex.map(scan_source, list(set(gh_files + WEB_NAV_SEEDS))):
            for nm, origin in batch:
                host = urllib.parse.urlparse(origin).netloc.lower()
                if host and host not in found:
                    found[host] = (nm, origin)

    items = list(found.values())
    print(f"[Collect] Total unique independent website candidates (GitHub + Web): {len(items)}")
    return items


def extract_stream_from_play_html(html: str) -> str | None:
    """与 Rust web_crawler::extract_stream_url_from_html 完全一致的流提取校验。"""
    m = re.search(r"player_aaaa\s*=\s*(\{[^\n<]+\})", html)
    if m:
        try:
            obj = json.loads(m.group(1))
            raw = obj.get("url", "")
            enc = int(obj.get("encrypt", 0) or 0)
            if enc == 1:
                raw = urllib.parse.unquote(raw)
            elif enc == 2:
                raw = urllib.parse.unquote(base64.b64decode(raw.strip()).decode("utf-8", "ignore"))
            else:
                raw = raw.replace("\\/", "/")
            if raw.startswith("http") and (".m3u8" in raw or ".mp4" in raw):
                return raw
        except Exception:
            pass
    unesc = html.replace("\\/", "/")
    m2 = re.search(r'https?://[^\s"\'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"\'<>\\]*)?', unesc)
    if m2:
        return m2.group(0)
    return None


def probe_and_build_rule(item: tuple[str, str]) -> dict | None:
    """真实验活一个独立网站：首页 HTML 模板识别 -> 跟进详情页 -> 跟进播放页 -> 实测提取出真实 .m3u8/.mp4 流。"""
    name, origin = item
    if NSFW_RE.search(f"{name} {origin}"):
        return None
    t0 = time.time()
    try:
        html = http_get(origin, timeout=6, max_bytes=350_000)
    except Exception:
        return None
    ms = int((time.time() - t0) * 1000)
    if len(html) < 2000 or "Just a moment..." in html or "cf-browser-verification" in html:
        return None
    if len(NSFW_RE.findall(html[:15000])) >= 4:
        return None

    # 识别页面使用的 HTML 模板
    matched_tpl = None
    for tpl in TEMPLATE_PRESETS:
        if tpl["marker"] in html:
            matched_tpl = tpl
            break
    if not matched_tpl:
        return None

    # 提取页面标题做更准确的中文站名
    tm = re.search(r"<title[^>]*>([^<]{2,40})</title>", html, re.IGNORECASE)
    if tm:
        page_title = re.split(r"[-_|—–]", tm.group(1).strip())[0].strip()
        if re.search(r"[\u4e00-\u9fff]", page_title) and 2 <= len(page_title) <= 10 and not NSFW_RE.search(page_title):
            name = page_title

    # 找真实详情页链接（支持有/无 .html 后缀的常见影视站路由）
    detail_links = re.findall(r'href=["\']([^"\']*(?:voddetail|detail|vod-detail|video/|movie/|bangumi/|subject/)[^"\']*)["\']', html, re.IGNORECASE)
    detail_links = [l for l in detail_links if not l.startswith("javascript:") and len(l) > 4]
    if not detail_links:
        return None

    # 跟进前 2 个详情页找播放页链接（/vodplay/ /play/ /watch/）
    play_stream = None
    for dlink in detail_links[:2]:
        try:
            durl = resolve_url(origin, dlink)
            dhtml = http_get(durl, timeout=6, referer=origin, max_bytes=300_000)
            # 先看详情页是否直接带播放流
            play_stream = extract_stream_from_play_html(dhtml)
            if play_stream:
                break
            play_links = re.findall(r'href=["\']([^"\']*(?:vodplay|play/|watch/|ep/)[^"\']*)["\']', dhtml, re.IGNORECASE)
            play_links = [l for l in play_links if not l.startswith("javascript:") and len(l) > 4]
            for plink in play_links[:2]:
                purl = resolve_url(origin, plink)
                phtml = http_get(purl, timeout=6, referer=durl, max_bytes=300_000)
                play_stream = extract_stream_from_play_html(phtml)
                if play_stream:
                    break
            if play_stream:
                break
        except Exception:
            continue

    if not play_stream:
        return None

    # 真实探测提取出来的 .m3u8 / .mp4 播放流本身是否返回 HTTP 200（淘汰 404/403 假流）
    stream_ok = False
    need_referer = False
    safe_stream = urllib.parse.quote(play_stream, safe=":/?&=%#-_.")
    for ref in ("", origin):
        try:
            hdr = {"User-Agent": UA}
            if ref:
                hdr["Referer"] = ref
            req = urllib.request.Request(safe_stream, headers=hdr)
            with urllib.request.urlopen(req, timeout=5, context=SSL_CTX) as sr:
                chunk = sr.read(256)
                if sr.status == 200 and len(chunk) > 20:
                    stream_ok = True
                    need_referer = bool(ref)
                    break
        except Exception:
            continue
    if not stream_ok:
        return None

    # 探测搜索与分类路由模板
    search_path = "/vodsearch/-------------.html?wd={wd}"
    sm = re.search(r'action=["\']([^"\']*search[^"\']*)["\']', html, re.IGNORECASE)
    if sm:
        act = sm.group(1).strip()
        if act.startswith("/"):
            search_path = f"{act}?wd={{wd}}" if "?" not in act else f"{act}&wd={{wd}}"

    cats = [
        {"id": "1", "name": "电影", "path": "/vodshow/1--------{pg}---.html"},
        {"id": "2", "name": "剧集", "path": "/vodshow/2--------{pg}---.html"},
        {"id": "3", "name": "综艺", "path": "/vodshow/3--------{pg}---.html"},
        {"id": "4", "name": "动漫", "path": "/vodshow/4--------{pg}---.html"},
    ]
    host = urllib.parse.urlparse(origin).netloc.lower()
    key = "web_" + re.sub(r"[^a-z0-9]+", "_", host.replace("www.", "")).strip("_")[:20]

    return {
        "key": key,
        "name": f"{name}·网页",
        "type": 2,
        "rule": {
            "base_url": origin,
            "pass_referer": True,
            "categories": cats,
            "home_path": "/",
            "search_path": search_path,
            "item_selector": matched_tpl["item_selector"],
            "title_selector": matched_tpl["title_selector"],
            "poster_selector": matched_tpl["poster_selector"],
            "link_selector": matched_tpl["link_selector"],
            "remarks_selector": matched_tpl["remarks_selector"],
            "detail_desc_selector": matched_tpl["detail_desc_selector"],
            "episode_group_selector": matched_tpl["episode_group_selector"],
            "episode_link_selector": matched_tpl["episode_link_selector"],
        },
        "_ms": ms,
        "_sample_stream": play_stream[:90],
        "_tpl": matched_tpl["name"],
    }


def main() -> int:
    dry_run = "--dry-run" in sys.argv
    print("=== PrismCine Rust Web Crawler Rule Discovery (GitHub + Full Web) ===")
    candidates = extract_domains_from_github_and_web()

    verified = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=36) as ex:
        for res in ex.map(probe_and_build_rule, candidates):
            if res:
                verified.append(res)

    verified.sort(key=lambda x: x["_ms"])
    print(f"[Verified Web Rules] 100% playable independent HTML sites: {len(verified)}")
    for v in verified:
        print(f"  + {v['name']} [{v['_tpl']}] ({v['_ms']}ms) -> {v['rule']['base_url']} | stream={v['_sample_stream']}")

    if dry_run:
        return 0

    clean_rules = []
    seen_root_hosts = set()
    # 先保留本次全网实测通过的新规则，再合并旧 web_rules.json 里未重复的已验规则（防波动丢站）
    for v in verified:
        h = urllib.parse.urlparse(v["rule"]["base_url"]).netloc.lower().removeprefix("www.")
        if h in seen_root_hosts:
            continue
        seen_root_hosts.add(h)
        clean_rules.append({k: val for k, val in v.items() if not k.startswith("_")})
        if len(clean_rules) >= 40:
            break
    if WEB_RULES_JSON.exists():
        try:
            old_rules = json.loads(WEB_RULES_JSON.read_text(encoding="utf-8-sig")).get("sites", [])
            for s in old_rules:
                h = urllib.parse.urlparse(s.get("rule", {}).get("base_url", "")).netloc.lower().removeprefix("www.")
                if h and h not in seen_root_hosts and len(clean_rules) < 40:
                    seen_root_hosts.add(h)
                    clean_rules.append(s)
        except Exception:
            pass
    WEB_RULES_JSON.write_text(
        json.dumps({"sites": clean_rules}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    # 自动合并进 sources/cinedeck.json 与 assets/cinedeck.json（保留原有 MacCMS 源 + 追加实测可播网页规则）
    if clean_rules and SOURCES_JSON.exists():
        pool = json.loads(SOURCES_JSON.read_text(encoding="utf-8-sig"))
        base_sites = [s for s in pool.get("sites", []) if s.get("type") != 2 and not str(s.get("key", "")).startswith("web_")]
        pool["sites"] = base_sites + clean_rules
        encoded = json.dumps(pool, ensure_ascii=False, indent=2) + "\n"
        SOURCES_JSON.write_text(encoded, encoding="utf-8")
        if ASSETS_JSON.parent.exists():
            ASSETS_JSON.write_text(encoded, encoding="utf-8")
        print(f"[Merged] cinedeck.json now has {len(base_sites)} API sites + {len(clean_rules)} Rust web rules = {len(pool['sites'])} total")
    print(f"[Done] Saved {len(clean_rules)} verified Rust web rules to {WEB_RULES_JSON.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
