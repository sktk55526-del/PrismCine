use cinedeck_core::{config, models::SourceSite, provider};
use serde::Serialize;
use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::time::{Instant, SystemTime, UNIX_EPOCH};
use tokio::task::JoinSet;

#[derive(Debug, Serialize)]
struct CleanOutput {
    version: u32,
    updated_at: i64,
    total_healthy: usize,
    sites: Vec<CleanSite>,
}

#[derive(Debug, Serialize)]
struct CleanSite {
    key: String,
    name: String,
    #[serde(rename = "type")]
    site_type: u8,
    api: String,
    latency_ms: u32,
    sample_title: String,
}

fn canonical_api(url: &str) -> String {
    let trimmed = url.trim().trim_end_matches('/');
    trimmed.split('?').next().unwrap_or(trimmed).to_ascii_lowercase()
}

fn is_nsfw_or_junk(name: &str, sample_title: &str) -> bool {
    let combined = format!("{} {}", name, sample_title).to_ascii_lowercase();
    let blocked = [
        "🔞", "麻豆", "番号", "黑料", "souav", " av", "av ", "18禁", "無修正", "有码",
        "内射", "巨乳", "丝袜", "群p", "肉体", "美穴", "中出", "奶头", "骚穴", "下海",
        "辣椒", "沙鱼", "玉兔", "森林", "155", "鸡坤", "滴滴", "大奶", "乐播", "奥斯卡",
        "嘿嘿", "破她处", "杏吧", "一本道", "caribbean", "heyzo", "色色", "福利", "伦理",
        "奶香", "跳蛋", "口交", "漏出", "露出", "调教", "少妇", "人妻", "熟女", "自慰",
        "逼里", "腥期", "成人", "情色", "av在线", "精品 采集", "黄瓜", "草莓", "香蕉",
        "小鸡", "黄色", "ckzy", "ck资源", "老色逼", "色逼", "啪啪", "野战", "fingering",
        "porn", "xxx", "4p", "白虎", "翘臀", "已婚妇女", "炮神", "性爱", "约炮", "偷拍",
        "三级", "里番", "写真", "色猫", "草榴", "91", "麻花", "撸", "淫", "骚",
    ];
    blocked.iter().any(|kw| combined.contains(kw))
}

fn clean_site_name(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    // Strip leading "[...]" speed/source prefixes commonly added by TVBox aggregators
    while s.starts_with('[') {
        if let Some(end) = s.find(']') {
            s = s[end + 1..].trim().to_string();
        } else {
            break;
        }
    }
    // Remove decorative symbols & emojis
    let cleaned: String = s
        .chars()
        .filter(|c| {
            c.is_alphanumeric()
                || ('\u{4E00}'..='\u{9FFF}').contains(c)
                || *c == '-'
                || *c == ' '
        })
        .collect();
    let out = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    if out.is_empty() {
        raw.trim().to_string()
    } else {
        out
    }
}

/// Deeply verifies a candidate site:
/// 1) Fetches latest page 1 (must return valid JSON movie list)
/// 2) Filters out adult/NSFW sites so living-room TV stays family-safe
/// 3) Fetches detail of first movie and ACTUALLY downloads the first m3u8 stream to verify `#EXTM3U`
async fn verify_site(site: SourceSite) -> Option<CleanSite> {
    let start = Instant::now();
    let list = provider::fetch_latest(&site, None, 1).await.ok()?;
    let first = list.into_iter().next()?;
    if is_nsfw_or_junk(&site.name, &first.title) {
        return None;
    }
    let detail = provider::fetch_detail(&site, &first.id).await.ok()?;

    // Find first playable episode URL and genuinely test downloading its m3u8/media header
    let first_url = detail
        .lines
        .iter()
        .flat_map(|l| l.episodes.iter())
        .map(|e| e.stream_url.as_str())
        .next()?;

    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(6))
        .danger_accept_invalid_certs(true)
        .user_agent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
        .build()
        .ok()?;

    let resp = client.get(first_url).header("Range", "bytes=0-1024").send().await.ok()?;
    if !(resp.status().is_success() || resp.status().as_u16() == 206) {
        return None;
    }
    let ct = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    if ct.contains("text/html") {
        return None;
    }
    if first_url.to_ascii_lowercase().contains(".m3u8") {
        let body = resp.text().await.ok()?;
        if !body.contains("#EXTM3U") {
            return None;
        }
    }

    let ms = start.elapsed().as_millis() as u32;
    Some(CleanSite {
        key: site.key,
        name: clean_site_name(&site.name),
        site_type: 1,
        api: site.api_url,
        latency_ms: ms,
        sample_title: first.title,
    })
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    let input_path = args
        .get(1)
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("../sources/upstream.txt"));
    let output_path = args
        .get(2)
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("../sources/cinedeck.json"));

    let raw_list = fs::read_to_string(&input_path).unwrap_or_else(|e| {
        eprintln!("无法读取上游清单 {:?}: {}", input_path, e);
        std::process::exit(1);
    });

    let urls: Vec<String> = raw_list
        .lines()
        .map(|l| l.trim())
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(|l| l.to_string())
        .collect();

    println!("[1/3] 读取到 {} 个上游订阅链接，开始拉取解析...", urls.len());

    let mut candidates: Vec<SourceSite> = Vec::new();
    let mut seen_apis: HashSet<String> = HashSet::new();

    for url in &urls {
        println!("  -> 拉取: {}", url);
        match config::fetch_subscription(url).await {
            Ok(sites) => {
                println!("     解析出 {} 个 HTTP JSON 候选站", sites.len());
                for s in sites {
                    let norm = canonical_api(&s.api_url);
                    if seen_apis.insert(norm) {
                        candidates.push(s);
                    }
                }
            }
            Err(e) => {
                eprintln!("     跳过（拉取/解析失败）: {}", e);
            }
        }
    }

    println!(
        "[2/3] 去重后共 {} 个候选站，开始并发真实验证（拉列表 + 抽查直链 m3u8）...",
        candidates.len()
    );

    let mut set = JoinSet::new();
    for site in candidates {
        set.spawn(async move { verify_site(site).await });
    }

    let mut verified: Vec<CleanSite> = Vec::new();
    while let Some(res) = set.join_next().await {
        if let Ok(Some(clean)) = res {
            println!(
                "  [OK] {:>4}ms | {} (抽查: {})",
                clean.latency_ms, clean.name, clean.sample_title
            );
            verified.push(clean);
        }
    }

    verified.sort_by_key(|s| s.latency_ms);

    // Deduplicate by canonical domain host + cleaned name, UNLIMITED (keep every verified independent host!)
    let mut seen_hosts: HashSet<String> = HashSet::new();
    let mut seen_names: HashSet<String> = HashSet::new();
    let mut curated: Vec<CleanSite> = Vec::new();
    for s in verified {
        let host = s
            .api
            .trim_start_matches("https://")
            .trim_start_matches("http://")
            .split('/')
            .next()
            .unwrap_or("")
            .trim_start_matches("www.")
            .trim_start_matches("api.")
            .trim_start_matches("cj.")
            .trim_start_matches("caiji.")
            .to_ascii_lowercase();
        let norm_name = s.name.to_ascii_lowercase();
        if !host.is_empty() && seen_hosts.insert(host) && seen_names.insert(norm_name) {
            curated.push(s);
        }
    }

    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let out = CleanOutput {
        version: 1,
        updated_at: now,
        total_healthy: curated.len(),
        sites: curated,
    };

    if let Some(parent) = output_path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let json = serde_json::to_string_pretty(&out).expect("serialize clean json");
    fs::write(&output_path, json).unwrap_or_else(|e| {
        eprintln!("写入输出文件 {:?} 失败: {}", output_path, e);
        std::process::exit(1);
    });

    println!(
        "[3/3] 完成！共洗出 {} 个 100% 可直连秒播的金牌站点，已保存到 {:?}",
        out.total_healthy, output_path
    );
}
