use crate::models::{
    CategoryItem, CoreError, Episode, MovieDetail, MovieSummary, PlayLine, SourceSite,
};
use base64::Engine as _;
use regex::{Regex, RegexBuilder};
use scraper::{ElementRef, Html, Selector};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::task::JoinSet;

pub const WEBRULE_PREFIX: &str = "webrule://";
pub const SNIFF_PREFIX: &str = "sniff://";

static WEB_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
static RE_PLAYER_AAAA: OnceLock<Regex> = OnceLock::new();
static RE_DIRECT_STREAM: OnceLock<Regex> = OnceLock::new();

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebCategoryRule {
    pub id: String,
    pub name: String,
    /// e.g. `"/vodshow/1--------{pg}---.html"`
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebCrawlRule {
    /// Site origin, e.g. `"https://example.com"`
    pub base_url: String,
    #[serde(default)]
    pub user_agent: String,
    #[serde(default)]
    pub referer: String,
    #[serde(default)]
    pub pass_referer: bool,
    #[serde(default)]
    pub categories: Vec<WebCategoryRule>,
    /// e.g. `"/vodshow/1--------{pg}---.html"` or `"/"`
    #[serde(default)]
    pub home_path: String,
    /// e.g. `"/vodsearch/-------------.html?wd={wd}"`
    #[serde(default)]
    pub search_path: String,
    /// CSS selector for each movie card
    #[serde(default = "default_item_selector")]
    pub item_selector: String,
    #[serde(default = "default_title_selector")]
    pub title_selector: String,
    #[serde(default)]
    pub title_attr: String,
    #[serde(default = "default_poster_selector")]
    pub poster_selector: String,
    #[serde(default)]
    pub poster_attr: String,
    #[serde(default = "default_link_selector")]
    pub link_selector: String,
    #[serde(default)]
    pub remarks_selector: String,
    #[serde(default)]
    pub detail_desc_selector: String,
    #[serde(default = "default_episode_group_selector")]
    pub episode_group_selector: String,
    #[serde(default = "default_episode_link_selector")]
    pub episode_link_selector: String,
    #[serde(default)]
    pub play_url_regex: String,
    /// When true, episode play page URLs are emitted as `sniff://<play_page_url>|Referer=<base>`
    /// so Android's headless `WebView` sniffer resolves JS/iframe-encrypted `.m3u8`/`.mp4` streams on demand.
    #[serde(default)]
    pub sniff: bool,
}

struct ParsedDetailPage {
    title: String,
    poster: String,
    desc: String,
    raw_groups: Vec<(String, Vec<(String, String)>)>,
}

fn default_item_selector() -> String {
    ".module-item, .vodlist_item, .stui-vodlist__box, .myui-vodlist__box".to_string()
}
fn default_title_selector() -> String {
    ".module-poster-item-title, .vodlist_title a, .title a, a[title]".to_string()
}
fn default_poster_selector() -> String {
    "img, .lazyload".to_string()
}
fn default_link_selector() -> String {
    "a[href]".to_string()
}
fn default_episode_group_selector() -> String {
    ".module-play-list-content, .content_playlist, .stui-content__playlist, .myui-content__list"
        .to_string()
}
fn default_episode_link_selector() -> String {
    "a[href]".to_string()
}

#[must_use]
pub fn is_web_rule(api_url: &str) -> bool {
    api_url.trim().starts_with(WEBRULE_PREFIX)
}

pub fn parse_rule(api_url: &str) -> Result<WebCrawlRule, CoreError> {
    let raw = api_url
        .trim()
        .strip_prefix(WEBRULE_PREFIX)
        .ok_or_else(|| CoreError::Parse {
            msg: "Not a webrule:// URL".to_string(),
        })?;
    serde_json::from_str::<WebCrawlRule>(raw).map_err(|e| CoreError::Parse {
        msg: format!("Invalid web crawl rule JSON: {e}"),
    })
}

#[must_use]
pub fn probe_target(api_url: &str) -> Option<String> {
    parse_rule(api_url).ok().map(|r| {
        if r.home_path.is_empty() {
            r.base_url
        } else {
            resolve_url(&r.base_url, &r.home_path.replace("{pg}", "1"))
        }
    })
}

fn build_client() -> Result<&'static reqwest::Client, CoreError> {
    if let Some(c) = WEB_CLIENT.get() {
        return Ok(c);
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .pool_max_idle_per_host(8)
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
        .build()
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;
    let _ = WEB_CLIENT.set(client);
    WEB_CLIENT.get().ok_or_else(|| CoreError::Network {
        msg: "Web HTTP client initialization failed".to_string(),
    })
}

#[must_use]
pub fn resolve_url(base: &str, href: &str) -> String {
    let h = href.trim();
    if h.is_empty() {
        return String::new();
    }
    if h.starts_with("http://") || h.starts_with("https://") {
        return h.to_string();
    }
    let clean_base = base.trim_end_matches('/');
    if h.starts_with("//") {
        let scheme = if clean_base.starts_with("http://") {
            "http:"
        } else {
            "https:"
        };
        return format!("{scheme}{h}");
    }
    if h.starts_with('/') {
        if let Some(idx) = clean_base.find("://") {
            let after = &clean_base[idx + 3..];
            let origin_end = after.find('/').map_or(clean_base.len(), |p| idx + 3 + p);
            return format!("{}{h}", &clean_base[..origin_end]);
        }
        return format!("{clean_base}{h}");
    }
    format!("{clean_base}/{h}")
}

async fn fetch_html(rule: &WebCrawlRule, url: &str) -> Result<String, CoreError> {
    let client = build_client()?;
    let mut req = client.get(url);
    if !rule.user_agent.trim().is_empty() {
        req = req.header("User-Agent", rule.user_agent.trim());
    }
    let referer = if rule.referer.trim().is_empty() {
        rule.base_url.trim()
    } else {
        rule.referer.trim()
    };
    if !referer.is_empty() {
        req = req.header("Referer", referer);
    }
    let resp = req
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(|e| CoreError::Network {
            msg: format!("fetch_html ({url}): {e}"),
        })?;
    resp.text().await.map_err(|e| CoreError::Network {
        msg: format!("read_html ({url}): {e}"),
    })
}

fn select_first_text_with(el: ElementRef<'_>, sel: &Selector, attr: &str) -> String {
    let Some(node) = el.select(sel).next() else {
        return String::new();
    };
    if !attr.is_empty() {
        if let Some(v) = node.value().attr(attr) {
            if !v.trim().is_empty() {
                return v.trim().to_string();
            }
        }
    }
    let txt = node.text().collect::<Vec<_>>().join(" ").trim().to_string();
    if !txt.is_empty() {
        return txt;
    }
    node.value()
        .attr("title")
        .or_else(|| node.value().attr("alt"))
        .unwrap_or("")
        .trim()
        .to_string()
}

fn select_first_text(el: ElementRef<'_>, selector_str: &str, attr: &str) -> String {
    let Ok(sel) = Selector::parse(selector_str) else {
        return String::new();
    };
    select_first_text_with(el, &sel, attr)
}

fn select_poster_with(el: ElementRef<'_>, sel: &Selector, attr: &str, base_url: &str) -> String {
    for node in el.select(sel) {
        let val = if attr.is_empty() {
            node.value()
                .attr("data-original")
                .or_else(|| node.value().attr("data-src"))
                .or_else(|| node.value().attr("data-lazy-src"))
                .or_else(|| node.value().attr("src"))
        } else {
            node.value().attr(attr)
        };
        if let Some(raw) = val {
            let trimmed = raw.trim();
            if !trimmed.is_empty() && !trimmed.starts_with("data:image") {
                return resolve_url(base_url, trimmed);
            }
        }
    }
    String::new()
}

fn select_poster(el: ElementRef<'_>, selector_str: &str, attr: &str, base_url: &str) -> String {
    let Ok(sel) = Selector::parse(selector_str) else {
        return String::new();
    };
    select_poster_with(el, &sel, attr, base_url)
}

fn select_href_with(el: ElementRef<'_>, sel: Option<&Selector>, base_url: &str) -> String {
    if let Some(h) = el.value().attr("href") {
        if !h.trim().is_empty() {
            return resolve_url(base_url, h);
        }
    }
    let Some(selector) = sel else {
        return String::new();
    };
    for node in el.select(selector) {
        if let Some(h) = node.value().attr("href") {
            let trimmed = h.trim();
            if !trimmed.is_empty() && !trimmed.starts_with("javascript:") && trimmed != "#" {
                return resolve_url(base_url, trimmed);
            }
        }
    }
    String::new()
}

#[must_use]
pub fn parse_movie_cards(html: &str, site: &SourceSite, rule: &WebCrawlRule) -> Vec<MovieSummary> {
    let doc = Html::parse_document(html);
    let Ok(item_sel) = Selector::parse(&rule.item_selector) else {
        return Vec::new();
    };
    // Pre-parse selectors once per page instead of re-parsing for every card
    let link_sel = Selector::parse(&rule.link_selector).ok();
    let title_sel = Selector::parse(&rule.title_selector).ok();
    let poster_sel = Selector::parse(&rule.poster_selector).ok();
    let remarks_sel = if rule.remarks_selector.is_empty() {
        None
    } else {
        Selector::parse(&rule.remarks_selector).ok()
    };

    let mut out = Vec::new();
    let mut seen = HashSet::new();

    for card in doc.select(&item_sel) {
        let link = select_href_with(card, link_sel.as_ref(), &rule.base_url);
        let title = title_sel.as_ref().map_or_else(String::new, |s| {
            select_first_text_with(card, s, &rule.title_attr)
        });
        if link.is_empty() || title.is_empty() || !seen.insert(link.clone()) {
            continue;
        }
        let poster = poster_sel.as_ref().map_or_else(String::new, |s| {
            select_poster_with(card, s, &rule.poster_attr, &rule.base_url)
        });
        let remarks = remarks_sel
            .as_ref()
            .map_or_else(String::new, |s| select_first_text_with(card, s, ""));
        out.push(MovieSummary {
            id: link,
            site_key: site.key.clone(),
            site_name: site.name.clone(),
            title,
            poster_url: poster,
            year: String::new(),
            category: "独立高清".to_string(),
            quality: if remarks.is_empty() {
                "HD".to_string()
            } else {
                remarks.clone()
            },
            remarks,
            description: String::new(),
            lines: Vec::new(),
            latency_ms: site.latency_ms,
        });
    }
    out
}

fn percent_decode_simple(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex_str) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(v) = u8::from_str_radix(hex_str, 16) {
                    out.push(v);
                    i += 3;
                    continue;
                }
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn attach_headers_if_needed(url: String, rule: &WebCrawlRule) -> String {
    if !rule.pass_referer {
        return url;
    }
    let referer = if rule.referer.trim().is_empty() {
        rule.base_url.trim()
    } else {
        rule.referer.trim()
    };
    if referer.is_empty() || url.contains("|Referer=") {
        url
    } else {
        format!("{url}|Referer={referer}")
    }
}

fn is_direct_media_link(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains(".m3u8") || lower.contains(".mp4")
}

const MAX_CUSTOM_REGEX_SIZE_BYTES: usize = 1 << 20;

fn compile_play_regex(pattern: &str) -> Option<Regex> {
    let trimmed = pattern.trim();
    if trimmed.is_empty() {
        return None;
    }
    RegexBuilder::new(trimmed)
        .size_limit(MAX_CUSTOM_REGEX_SIZE_BYTES)
        .build()
        .ok()
}

fn extract_stream_url_with_regex(
    html: &str,
    rule: &WebCrawlRule,
    custom_re: Option<&Regex>,
) -> Option<String> {
    let unescaped = html.replace("\\/", "/");

    // 1) Custom regex from rule (size-bounded & precompiled when called in loops)
    if let Some(re) = custom_re {
        if let Some(caps) = re.captures(&unescaped) {
            let matched = caps
                .get(1)
                .or_else(|| caps.get(0))
                .map(|m| m.as_str().trim());
            if let Some(u) =
                matched.filter(|s| s.starts_with("http://") || s.starts_with("https://"))
            {
                return Some(attach_headers_if_needed(u.to_string(), rule));
            }
        }
    }

    // 2) MacCMS `var player_aaaa={...}` JSON block (compiled once globally)
    let re_aaaa = RE_PLAYER_AAAA.get_or_init(|| {
        Regex::new(r"player_aaaa\s*=\s*(\{[^\n<]+\})").expect("valid player_aaaa regex")
    });
    if let Some(caps) = re_aaaa.captures(html) {
        if let Some(json_str) = caps.get(1).map(|m| m.as_str()) {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(json_str) {
                if let Some(raw_url) = val.get("url").and_then(|v| v.as_str()) {
                    let encrypt = val
                        .get("encrypt")
                        .and_then(serde_json::Value::as_i64)
                        .unwrap_or(0);
                    let decoded = match encrypt {
                        1 => percent_decode_simple(raw_url),
                        2 => base64::engine::general_purpose::STANDARD
                            .decode(raw_url.trim())
                            .ok()
                            .and_then(|b| String::from_utf8(b).ok())
                            .map_or_else(|| raw_url.to_string(), |s| percent_decode_simple(&s)),
                        _ => raw_url.replace("\\/", "/"),
                    };
                    if decoded.starts_with("http://") || decoded.starts_with("https://") {
                        return Some(attach_headers_if_needed(decoded, rule));
                    }
                }
            }
        }
    }

    // 3) Direct .m3u8 or .mp4 URL anywhere in page/scripts (compiled once globally)
    let re_stream = RE_DIRECT_STREAM.get_or_init(|| {
        Regex::new(r#"https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?"#)
            .expect("valid direct stream regex")
    });
    if let Some(m) = re_stream.find(&unescaped) {
        return Some(attach_headers_if_needed(m.as_str().to_string(), rule));
    }

    None
}

/// Smart stream extractor for independent web player pages:
/// 1) Custom regex if configured in rule (compiled with 1 MiB size limit)
/// 2) `MacCMS` `player_aaaa = { "url": "...", "encrypt": 0|1|2 }` (auto URL-decode & Base64-decode)
/// 3) Direct `.m3u8` / `.mp4` URLs anywhere in HTML or JS (unescaping `\/`)
#[must_use]
pub fn extract_stream_url_from_html(html: &str, rule: &WebCrawlRule) -> Option<String> {
    let custom_re = compile_play_regex(&rule.play_url_regex);
    extract_stream_url_with_regex(html, rule, custom_re.as_ref())
}

pub fn fetch_categories(site: &SourceSite) -> Result<Vec<CategoryItem>, CoreError> {
    let rule = parse_rule(&site.api_url)?;
    Ok(rule
        .categories
        .into_iter()
        .map(|c| CategoryItem {
            id: c.id,
            name: c.name,
        })
        .collect())
}

pub async fn fetch_latest(
    site: &SourceSite,
    category_id: Option<&str>,
    page: u32,
) -> Result<Vec<MovieSummary>, CoreError> {
    let rule = parse_rule(&site.api_url)?;
    let pg = page.max(1).to_string();
    let path = if let Some(cid) = category_id.filter(|s| !s.trim().is_empty()) {
        rule.categories
            .iter()
            .find(|c| c.id == cid.trim())
            .map_or(rule.home_path.as_str(), |c| c.path.as_str())
    } else if !rule.home_path.is_empty() {
        rule.home_path.as_str()
    } else {
        rule.categories.first().map_or("/", |c| c.path.as_str())
    };
    let target_url = resolve_url(&rule.base_url, &path.replace("{pg}", &pg));
    let html = fetch_html(&rule, &target_url).await?;
    Ok(parse_movie_cards(&html, site, &rule))
}

pub async fn search_site(site: &SourceSite, keyword: &str) -> Result<Vec<MovieSummary>, CoreError> {
    let rule = parse_rule(&site.api_url)?;
    if rule.search_path.trim().is_empty() {
        return Ok(Vec::new());
    }
    let encoded_kw: String = keyword
        .bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect();
    let target_url = resolve_url(
        &rule.base_url,
        &rule.search_path.replace("{wd}", &encoded_kw),
    );
    let html = fetch_html(&rule, &target_url).await?;
    Ok(parse_movie_cards(&html, site, &rule))
}

fn parse_detail_page(html: &str, site: &SourceSite, rule: &WebCrawlRule) -> ParsedDetailPage {
    let doc = Html::parse_document(html);
    let root = doc.root_element();
    let title = select_first_text(root, "h1, .title, title", "");
    let poster = select_poster(
        root,
        &rule.poster_selector,
        &rule.poster_attr,
        &rule.base_url,
    );
    let desc = if rule.detail_desc_selector.is_empty() {
        String::new()
    } else {
        select_first_text(root, &rule.detail_desc_selector, "")
    };

    let mut raw_groups = Vec::new();
    if let (Ok(grp_sel), Ok(ep_sel)) = (
        Selector::parse(&rule.episode_group_selector),
        Selector::parse(&rule.episode_link_selector),
    ) {
        for (g_idx, grp) in doc.select(&grp_sel).enumerate() {
            let mut eps = Vec::new();
            for a in grp.select(&ep_sel) {
                if let Some(href) = a.value().attr("href") {
                    let resolved = resolve_url(&rule.base_url, href);
                    let ep_name = a.text().collect::<Vec<_>>().join(" ").trim().to_string();
                    if !resolved.is_empty() && !ep_name.is_empty() {
                        eps.push((ep_name, resolved));
                    }
                }
            }
            if !eps.is_empty() {
                raw_groups.push((format!("{} · 线路{}", site.name, g_idx + 1), eps));
            }
        }
    }

    ParsedDetailPage {
        title,
        poster,
        desc,
        raw_groups,
    }
}

fn build_sniff_or_direct_url(ep_page_url: String, rule: &WebCrawlRule) -> String {
    if is_direct_media_link(&ep_page_url) {
        attach_headers_if_needed(ep_page_url, rule)
    } else {
        format!(
            "{SNIFF_PREFIX}{}",
            attach_headers_if_needed(ep_page_url, rule)
        )
    }
}

async fn resolve_play_lines(
    raw_groups: Vec<(String, Vec<(String, String)>)>,
    site: &SourceSite,
    rule: &WebCrawlRule,
) -> Vec<PlayLine> {
    let mut lines = Vec::new();
    if rule.sniff {
        for (line_name, raw_eps) in raw_groups.into_iter().take(6) {
            let episodes: Vec<Episode> = raw_eps
                .into_iter()
                .take(500)
                .enumerate()
                .map(|(i, (ep_title, ep_page_url))| Episode {
                    index: u32::try_from(i + 1).unwrap_or(u32::MAX),
                    title: ep_title,
                    stream_url: build_sniff_or_direct_url(ep_page_url, rule),
                })
                .collect();
            if !episodes.is_empty() {
                lines.push(PlayLine {
                    name: line_name,
                    episodes,
                    latency_ms: site.latency_ms,
                    healthy: true,
                });
            }
        }
        return lines;
    }

    let custom_re: Option<Arc<Regex>> = compile_play_regex(&rule.play_url_regex).map(Arc::new);
    for (line_idx, (line_name, raw_eps)) in raw_groups.into_iter().take(6).enumerate() {
        let all_eps: Vec<(String, String)> = raw_eps.into_iter().take(500).collect();
        let prefetch_n = if line_idx == 0 { 6 } else { 2 }.min(all_eps.len());
        let mut set = JoinSet::new();
        for (ep_i, (ep_title, ep_page_url)) in all_eps.iter().take(prefetch_n).cloned().enumerate()
        {
            let r_clone = rule.clone();
            let play_re = custom_re.clone();
            set.spawn(async move {
                if is_direct_media_link(&ep_page_url) {
                    return (
                        ep_i,
                        ep_title,
                        attach_headers_if_needed(ep_page_url, &r_clone),
                    );
                }
                if let Ok(page_html) = fetch_html(&r_clone, &ep_page_url).await {
                    if let Some(stream) =
                        extract_stream_url_with_regex(&page_html, &r_clone, play_re.as_deref())
                    {
                        return (ep_i, ep_title, stream);
                    }
                }
                (
                    ep_i,
                    ep_title,
                    format!(
                        "{SNIFF_PREFIX}{}",
                        attach_headers_if_needed(ep_page_url, &r_clone)
                    ),
                )
            });
        }
        let mut resolved_map = HashMap::new();
        while let Some(res) = set.join_next().await {
            if let Ok((idx, ep_title, stream_url)) = res {
                resolved_map.insert(idx, (ep_title, stream_url));
            }
        }
        let episodes: Vec<Episode> = all_eps
            .into_iter()
            .enumerate()
            .map(|(i, (ep_title, ep_page_url))| {
                let (title, stream_url) = resolved_map
                    .remove(&i)
                    .unwrap_or_else(|| (ep_title, build_sniff_or_direct_url(ep_page_url, rule)));
                Episode {
                    index: u32::try_from(i + 1).unwrap_or(u32::MAX),
                    title,
                    stream_url,
                }
            })
            .collect();
        if !episodes.is_empty() {
            lines.push(PlayLine {
                name: line_name,
                episodes,
                latency_ms: site.latency_ms,
                healthy: true,
            });
        }
    }
    lines
}

pub async fn fetch_detail(site: &SourceSite, movie_url: &str) -> Result<MovieDetail, CoreError> {
    let rule = parse_rule(&site.api_url)?;
    let detail_url = resolve_url(&rule.base_url, movie_url);
    let html = fetch_html(&rule, &detail_url).await?;

    let parsed = parse_detail_page(&html, site, &rule);
    let mut lines = resolve_play_lines(parsed.raw_groups, site, &rule).await;

    if lines.is_empty() {
        if let Some(stream) = extract_stream_url_from_html(&html, &rule) {
            lines.push(PlayLine {
                name: format!("{} · 直连", site.name),
                episodes: vec![Episode {
                    index: 1,
                    title: "正片".to_string(),
                    stream_url: stream,
                }],
                latency_ms: site.latency_ms,
                healthy: true,
            });
        } else if rule.sniff {
            lines.push(PlayLine {
                name: format!("{} · 嗅探", site.name),
                episodes: vec![Episode {
                    index: 1,
                    title: "正片".to_string(),
                    stream_url: format!(
                        "{SNIFF_PREFIX}{}",
                        attach_headers_if_needed(detail_url.clone(), &rule)
                    ),
                }],
                latency_ms: site.latency_ms,
                healthy: true,
            });
        }
    }

    Ok(MovieDetail {
        id: detail_url,
        site_key: site.key.clone(),
        title: if parsed.title.is_empty() {
            site.name.clone()
        } else {
            parsed.title
        },
        poster_url: parsed.poster,
        year: String::new(),
        area: String::new(),
        category: "独立高清".to_string(),
        quality: "HD".to_string(),
        description: parsed.desc,
        lines,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_rule() -> WebCrawlRule {
        WebCrawlRule {
            base_url: "https://demo-hd.example".to_string(),
            user_agent: String::new(),
            referer: String::new(),
            pass_referer: true,
            categories: vec![WebCategoryRule {
                id: "1".to_string(),
                name: "电影".to_string(),
                path: "/list/1-{pg}.html".to_string(),
            }],
            home_path: "/list/1-{pg}.html".to_string(),
            search_path: "/search?wd={wd}".to_string(),
            item_selector: ".module-item".to_string(),
            title_selector: ".module-poster-item-title".to_string(),
            title_attr: String::new(),
            poster_selector: "img".to_string(),
            poster_attr: String::new(),
            link_selector: "a".to_string(),
            remarks_selector: ".module-item-note".to_string(),
            detail_desc_selector: ".desc".to_string(),
            episode_group_selector: ".module-play-list-content".to_string(),
            episode_link_selector: "a".to_string(),
            play_url_regex: String::new(),
            sniff: false,
        }
    }

    #[test]
    fn test_parse_movie_cards_and_relative_urls() {
        let html = r#"
        <div class="module-item">
          <a href="/vod/123.html">
            <img data-original="/upload/poster.jpg" />
            <div class="module-item-note">4K HDR</div>
            <div class="module-poster-item-title">星际穿越</div>
          </a>
        </div>"#;
        let site = SourceSite {
            key: "demo_web".to_string(),
            name: "测试独立站".to_string(),
            api_url: "webrule://{}".to_string(),
            enabled: true,
            latency_ms: Some(42),
            healthy: true,
        };
        let cards = parse_movie_cards(html, &site, &sample_rule());
        assert_eq!(cards.len(), 1);
        assert_eq!(cards[0].title, "星际穿越");
        assert_eq!(cards[0].id, "https://demo-hd.example/vod/123.html");
        assert_eq!(
            cards[0].poster_url,
            "https://demo-hd.example/upload/poster.jpg"
        );
        assert_eq!(cards[0].quality, "4K HDR");
    }

    #[test]
    fn test_extract_player_aaaa_base64_and_referer() {
        let encoded = base64::engine::general_purpose::STANDARD
            .encode("https://cdn.demo.example/video/index.m3u8");
        let html = format!(
            r#"<script>var player_aaaa={{"flag":"play","encrypt":2,"url":"{encoded}"}}</script>"#
        );
        let stream =
            extract_stream_url_from_html(&html, &sample_rule()).expect("should extract m3u8");
        assert_eq!(
            stream,
            "https://cdn.demo.example/video/index.m3u8|Referer=https://demo-hd.example"
        );
    }

    #[test]
    fn test_extract_escaped_direct_m3u8() {
        let html = r#"<script>const cfg = {"src": "https:\/\/hls.demo.example\/live\/01.m3u8?token=abc"};</script>"#;
        let mut r = sample_rule();
        r.pass_referer = false;
        let stream = extract_stream_url_from_html(html, &r).expect("should extract escaped m3u8");
        assert_eq!(stream, "https://hls.demo.example/live/01.m3u8?token=abc");
    }

    #[test]
    fn test_resolve_url_handles_protocol_relative_and_paths() {
        assert_eq!(
            resolve_url("https://demo.example/sub/page", "//cdn.example/img.jpg"),
            "https://cdn.example/img.jpg"
        );
        assert_eq!(
            resolve_url("http://demo.example/sub", "//cdn.example/img.jpg"),
            "http://cdn.example/img.jpg"
        );
        assert_eq!(
            resolve_url("https://demo.example/sub/page", "/vod/1.html"),
            "https://demo.example/vod/1.html"
        );
        assert_eq!(
            resolve_url("https://demo.example/", "vod/1.html"),
            "https://demo.example/vod/1.html"
        );
        assert_eq!(resolve_url("https://demo.example", "   "), "");
    }
}
