use crate::models::{CategoryItem, CoreError, Episode, MovieDetail, MovieSummary, PlayLine, SourceSite};
use serde::Deserialize;
use std::sync::OnceLock;
use std::time::Duration;

static SHARED_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();

/// Runtime family-safety filter ("客厅儿童锁") for category names.
/// Hides legacy adult/borderline sub-categories (e.g. "伦理片", "里番", "擦边短剧")
/// on otherwise mainstream movie/drama/anime sites.
pub fn is_blocked_category(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    const CN_BLOCKED: &[&str] = &[
        "伦理", "福利", "里番", "擦边", "成人", "18禁", "情色", "色情",
        "三级", "写真", "无码", "有码", "探花", "人妻", "熟女", "巨乳",
        "爆乳", "乱伦", "淫妻", "绿帽", "嫖娼", "偷拍", "麻豆", "糖心",
        "杏吧", "草榴", "国产传媒", "美女热舞", "小姐姐", "诱惑", "两性",
        "女优", "番号", "中文字幕", "色诱", "情欲", "私拍",
    ];
    if CN_BLOCKED.iter().any(|kw| trimmed.contains(kw)) {
        return true;
    }
    const ASCII_BLOCKED: &[&str] = &[
        "porn", "hentai", "nsfw", "18+", "adult", "jav", "fc2-ppv", "xxx",
        "av解说", "日本av", "国产av", "韩国av", "欧美av",
    ];
    if ASCII_BLOCKED.iter().any(|kw| lower.contains(kw)) {
        return true;
    }
    lower == "av" || lower == "r18" || lower == "18x"
}

/// Runtime family-safety filter for movie titles and category labels.
/// Carefully avoids blocking legitimate mainstream titles (e.g. "Avatar").
pub fn is_blocked_movie(title: &str, category: &str) -> bool {
    if is_blocked_category(category) {
        return true;
    }
    let trimmed = title.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    const TITLE_BLOCKED: &[&str] = &[
        "伦理片", "三级片", "无码", "有码", "里番", "探花", "嫖娼",
        "麻豆传媒", "糖心vlog", "国产传媒", "杏吧", "草榴", "偷拍",
        "乱伦", "淫妻", "绿帽", "巨乳", "爆乳", "女优", "擦边",
        "福利姬", "成人视频", "18禁",
    ];
    if TITLE_BLOCKED.iter().any(|kw| trimmed.contains(kw)) {
        return true;
    }
    const TITLE_ASCII_BLOCKED: &[&str] = &["porn", "hentai", "nsfw", "fc2-ppv", "jav"];
    TITLE_ASCII_BLOCKED.iter().any(|kw| lower.contains(kw))
}

#[derive(Debug, Deserialize)]
struct MacCmsResponse {
    #[serde(default)]
    list: Vec<MacCmsItem>,
    #[serde(default, rename = "class")]
    classes: Vec<MacCmsClass>,
}

#[derive(Debug, Deserialize)]
struct MacCmsClass {
    #[serde(default)]
    type_id: serde_json::Value,
    #[serde(default)]
    type_name: String,
}

#[derive(Debug, Deserialize)]
struct MacCmsItem {
    #[serde(default)]
    vod_id: serde_json::Value,
    #[serde(default)]
    vod_name: String,
    #[serde(default)]
    vod_pic: String,
    #[serde(default)]
    vod_year: String,
    #[serde(default)]
    vod_area: String,
    #[serde(default)]
    type_name: String,
    #[serde(default)]
    vod_remarks: String,
    #[serde(default)]
    vod_content: String,
    #[serde(default)]
    vod_play_from: String,
    #[serde(default)]
    vod_play_url: String,
}

fn value_to_id(v: &serde_json::Value) -> String {
    match v {
        serde_json::Value::String(s) => s.clone(),
        serde_json::Value::Number(n) => n.to_string(),
        _ => String::new(),
    }
}

fn strip_html_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out.trim().to_string()
}

fn clean_api_base(api_url: &str) -> String {
    let trimmed = api_url.trim();
    if let Some((base, query)) = trimmed.split_once('?') {
        let kept: Vec<&str> = query
            .split('&')
            .filter(|kv| {
                let k = kv.split('=').next().unwrap_or("").trim().to_ascii_lowercase();
                !k.is_empty() && k != "ac" && k != "pg" && k != "wd" && k != "ids"
            })
            .collect();
        if kept.is_empty() {
            base.to_string()
        } else {
            format!("{}?{}", base, kept.join("&"))
        }
    } else {
        trimmed.to_string()
    }
}

fn is_webpage_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    let path_only = lower.split('?').next().unwrap_or(&lower);
    path_only.ends_with(".html")
        || path_only.ends_with(".htm")
        || path_only.ends_with(".shtml")
        || lower.contains("v.qq.com/")
        || lower.contains("iqiyi.com/")
        || lower.contains("youku.com/")
        || lower.contains("mgtv.com/")
        || lower.contains("bilibili.com/bangumi")
}

fn is_direct_stream_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains(".m3u8")
        || lower.contains(".mp4")
        || lower.contains(".mkv")
        || lower.contains(".flv")
        || lower.contains(".ts")
        || lower.contains("m3u8")
}

/// Parses standard MacCMS `vod_play_from` ("m3u8$$$backup") and `vod_play_url`
/// ("第01集$https://a.m3u8#第02集$https://b.m3u8$$$HD$https://c.m3u8") into PlayLines.
/// Automatically filters out HTML web-player pages (e.g., v.qq.com/*.html) that MPV cannot play directly.
pub fn parse_play_lines(play_from: &str, play_url: &str) -> Vec<PlayLine> {
    let from_parts: Vec<&str> = play_from.split("$$$").collect();
    let url_groups: Vec<&str> = play_url.split("$$$").collect();

    let mut direct_lines = Vec::new();
    let mut other_lines = Vec::new();
    for (idx, group) in url_groups.iter().enumerate() {
        let line_name = from_parts
            .get(idx)
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .unwrap_or("默认线路")
            .to_string();

        let mut episodes = Vec::new();
        for (ep_idx, raw_ep) in group.split('#').enumerate() {
            let trimmed = raw_ep.trim();
            if trimmed.is_empty() {
                continue;
            }
            let (ep_title, stream_url) = match trimmed.split_once('$') {
                Some((t, u)) => (t.trim().to_string(), u.trim().to_string()),
                None => (format!("第 {:02} 集", ep_idx + 1), trimmed.to_string()),
            };
            if (stream_url.starts_with("http://") || stream_url.starts_with("https://"))
                && !is_webpage_url(&stream_url)
            {
                episodes.push(Episode {
                    index: (episodes.len() + 1) as u32,
                    title: ep_title,
                    stream_url,
                });
            }
        }

        if !episodes.is_empty() {
            let looks_direct = line_name.to_ascii_lowercase().contains("m3u8")
                || episodes.first().map(|e| is_direct_stream_url(&e.stream_url)).unwrap_or(false);
            let line = PlayLine {
                name: line_name,
                episodes,
                latency_ms: None,
                healthy: true,
            };
            if looks_direct {
                direct_lines.push(line);
            } else {
                other_lines.push(line);
            }
        }
    }
    direct_lines.extend(other_lines);
    direct_lines
}

fn build_client() -> Result<&'static reqwest::Client, CoreError> {
    if let Some(c) = SHARED_CLIENT.get() {
        return Ok(c);
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(8))
        .pool_max_idle_per_host(8)
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent("CineDeck/0.1 (Android; Rust)")
        .build()
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;
    let _ = SHARED_CLIENT.set(client);
    Ok(SHARED_CLIENT.get().expect("client initialized"))
}

pub async fn fetch_categories(site: &SourceSite) -> Result<Vec<CategoryItem>, CoreError> {
    let raw_cats = if crate::web_crawler::is_web_rule(&site.api_url) {
        crate::web_crawler::fetch_categories(site).await?
    } else {
        let client = build_client()?;
        let base = clean_api_base(&site.api_url);
        let sep = if base.contains('?') { '&' } else { '?' };
        let url = format!("{}{}ac=list", base, sep);

        let resp = client
            .get(&url)
            .send()
            .await
            .map_err(|e| CoreError::Network { msg: e.to_string() })?;
        let data: MacCmsResponse = resp
            .json()
            .await
            .map_err(|e| CoreError::Parse { msg: e.to_string() })?;

        data.classes
            .into_iter()
            .filter_map(|c| {
                let id = value_to_id(&c.type_id);
                let name = c.type_name.trim().to_string();
                if id.is_empty() || name.is_empty() {
                    None
                } else {
                    Some(CategoryItem { id, name })
                }
            })
            .collect()
    };

    Ok(raw_cats
        .into_iter()
        .filter(|c| !is_blocked_category(&c.name))
        .collect())
}

pub async fn fetch_latest(
    site: &SourceSite,
    category_id: Option<&str>,
    page: u32,
) -> Result<Vec<MovieSummary>, CoreError> {
    let raw_items = if crate::web_crawler::is_web_rule(&site.api_url) {
        crate::web_crawler::fetch_latest(site, category_id, page).await?
    } else {
        let client = build_client()?;
        let base = clean_api_base(&site.api_url);
        let sep = if base.contains('?') { '&' } else { '?' };
        let mut url = format!("{}{}ac=videolist&pg={}", base, sep, page.max(1));
        if let Some(tid) = category_id.filter(|s| !s.trim().is_empty()) {
            url.push_str(&format!("&t={}", tid.trim()));
        }

        let resp = client
            .get(&url)
            .send()
            .await
            .map_err(|e| CoreError::Network { msg: e.to_string() })?;
        let data: MacCmsResponse = resp
            .json()
            .await
            .map_err(|e| CoreError::Parse { msg: e.to_string() })?;

        data.list
            .into_iter()
            .map(|item| {
                let lines = parse_play_lines(&item.vod_play_from, &item.vod_play_url);
                MovieSummary {
                    id: value_to_id(&item.vod_id),
                    site_key: site.key.clone(),
                    site_name: site.name.clone(),
                    title: item.vod_name,
                    poster_url: item.vod_pic,
                    year: item.vod_year,
                    category: item.type_name,
                    quality: if item.vod_remarks.is_empty() {
                        "HD".to_string()
                    } else {
                        item.vod_remarks.clone()
                    },
                    remarks: item.vod_remarks,
                    description: strip_html_tags(&item.vod_content),
                    lines,
                    latency_ms: site.latency_ms,
                }
            })
            .collect()
    };

    Ok(raw_items
        .into_iter()
        .filter(|m| !is_blocked_movie(&m.title, &m.category))
        .collect())
}

pub async fn search_site(site: &SourceSite, keyword: &str) -> Result<Vec<MovieSummary>, CoreError> {
    let raw_items = if crate::web_crawler::is_web_rule(&site.api_url) {
        crate::web_crawler::search_site(site, keyword).await?
    } else {
        let client = build_client()?;
        let base = clean_api_base(&site.api_url);
        let sep = if base.contains('?') { '&' } else { '?' };
        let url = format!("{}{}ac=videolist&wd={}", base, sep, keyword);

        let resp = client
            .get(&url)
            .send()
            .await
            .map_err(|e| CoreError::Network { msg: e.to_string() })?;
        let data: MacCmsResponse = resp
            .json()
            .await
            .map_err(|e| CoreError::Parse { msg: e.to_string() })?;

        data.list
            .into_iter()
            .map(|item| {
                let lines = parse_play_lines(&item.vod_play_from, &item.vod_play_url);
                MovieSummary {
                    id: value_to_id(&item.vod_id),
                    site_key: site.key.clone(),
                    site_name: site.name.clone(),
                    title: item.vod_name,
                    poster_url: item.vod_pic,
                    year: item.vod_year,
                    category: item.type_name,
                    quality: if item.vod_remarks.is_empty() {
                        "HD".to_string()
                    } else {
                        item.vod_remarks.clone()
                    },
                    remarks: item.vod_remarks,
                    description: strip_html_tags(&item.vod_content),
                    lines,
                    latency_ms: site.latency_ms,
                }
            })
            .collect()
    };

    Ok(raw_items
        .into_iter()
        .filter(|m| !is_blocked_movie(&m.title, &m.category))
        .collect())
}

pub async fn fetch_detail(site: &SourceSite, movie_id: &str) -> Result<MovieDetail, CoreError> {
    if crate::web_crawler::is_web_rule(&site.api_url) {
        return crate::web_crawler::fetch_detail(site, movie_id).await;
    }
    let client = build_client()?;
    let base = clean_api_base(&site.api_url);
    let sep = if base.contains('?') { '&' } else { '?' };
    let url = format!("{}{}ac=detail&ids={}", base, sep, movie_id);

    let resp = client
        .get(&url)
        .send()
        .await
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;
    let data: MacCmsResponse = resp
        .json()
        .await
        .map_err(|e| CoreError::Parse { msg: e.to_string() })?;

    let item = data.list.into_iter().next().ok_or_else(|| CoreError::Parse {
        msg: format!("Movie id {} not found", movie_id),
    })?;

    let lines = parse_play_lines(&item.vod_play_from, &item.vod_play_url);

    Ok(MovieDetail {
        id: value_to_id(&item.vod_id),
        site_key: site.key.clone(),
        title: item.vod_name,
        poster_url: item.vod_pic,
        year: item.vod_year,
        area: item.vod_area,
        category: item.type_name,
        quality: if item.vod_remarks.is_empty() {
            "HD".to_string()
        } else {
            item.vod_remarks
        },
        description: strip_html_tags(&item.vod_content),
        lines,
    })
}
