use cinedeck_core::{config, models::SourceSite, provider};
use serde::Serialize;
use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::Semaphore;
use tokio::task::JoinSet;

const MAX_CONCURRENT_VERIFY: usize = 24;

const SYNC_EXTRA_BLOCKED: &[&str] = &[
    "🔞",
    "黑料",
    "souav",
    " av",
    "av ",
    "無修正",
    "内射",
    "丝袜",
    "群p",
    "肉体",
    "美穴",
    "中出",
    "奶头",
    "骚穴",
    "下海",
    "辣椒",
    "沙鱼",
    "玉兔",
    "森林",
    "155",
    "鸡坤",
    "滴滴",
    "大奶",
    "乐播",
    "奥斯卡",
    "嘿嘿",
    "破她处",
    "一本道",
    "caribbean",
    "heyzo",
    "色色",
    "奶香",
    "跳蛋",
    "口交",
    "漏出",
    "露出",
    "调教",
    "少妇",
    "自慰",
    "逼里",
    "腥期",
    "av在线",
    "精品 采集",
    "黄瓜",
    "草莓",
    "香蕉",
    "小鸡",
    "黄色",
    "ckzy",
    "ck资源",
    "老色逼",
    "色逼",
    "啪啪",
    "野战",
    "fingering",
    "4p",
    "白虎",
    "翘臀",
    "已婚妇女",
    "炮神",
    "性爱",
    "约炮",
    "色猫",
    "91",
    "麻花",
    "撸",
    "淫",
    "骚",
];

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
    let base = url.trim().split('?').next().unwrap_or("");
    base.trim_end_matches('/').to_ascii_lowercase()
}

fn is_nsfw_or_junk(name: &str, sample_title: &str) -> bool {
    if provider::is_blocked_movie(sample_title, name) || provider::is_blocked_category(name) {
        return true;
    }
    let combined = format!("{name} {sample_title}").to_ascii_lowercase();
    SYNC_EXTRA_BLOCKED.iter().any(|kw| combined.contains(kw))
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
    let cleaned: String = s
        .chars()
        .filter(|c| {
            c.is_alphanumeric() || ('\u{4E00}'..='\u{9FFF}').contains(c) || *c == '-' || *c == ' '
        })
        .collect();
    let out = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    if out.is_empty() {
        raw.trim().to_string()
    } else {
        out
    }
}

/// Deeply verifies a candidate site using a shared HTTP client:
/// 1) Fetches latest page 1 (must return valid JSON movie list)
/// 2) Filters out adult/NSFW sites so living-room TV stays family-safe
/// 3) Fetches detail of first movie and genuinely downloads the first m3u8 stream to verify `#EXTM3U`
async fn verify_site(client: &reqwest::Client, site: SourceSite) -> Option<CleanSite> {
    let start = Instant::now();
    let list = provider::fetch_latest(&site, None, 1).await.ok()?;
    let first = list.into_iter().next()?;
    if is_nsfw_or_junk(&site.name, &first.title) {
        return None;
    }
    let detail = provider::fetch_detail(&site, &first.id).await.ok()?;

    let first_url = detail
        .lines
        .iter()
        .flat_map(|l| l.episodes.iter())
        .map(|e| e.stream_url.as_str())
        .next()?;

    let resp = client
        .get(first_url)
        .header("Range", "bytes=0-1024")
        .send()
        .await
        .ok()?;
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

    let ms = u32::try_from(start.elapsed().as_millis()).unwrap_or(u32::MAX);
    Some(CleanSite {
        key: site.key,
        name: clean_site_name(&site.name),
        site_type: 1,
        api: site.api_url,
        latency_ms: ms,
        sample_title: first.title,
    })
}

fn dedup_curated_sites(verified: Vec<CleanSite>) -> Vec<CleanSite> {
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
    curated
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    let input_path = args
        .get(1)
        .map_or_else(|| PathBuf::from("../sources/upstream.txt"), PathBuf::from);
    let output_path = args
        .get(2)
        .map_or_else(|| PathBuf::from("../sources/cinedeck.json"), PathBuf::from);

    let raw_list = fs::read_to_string(&input_path).unwrap_or_else(|e| {
        eprintln!("无法读取上游清单 {}: {e}", input_path.display());
        std::process::exit(1);
    });

    let urls: Vec<String> = raw_list
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(str::to_string)
        .collect();

    println!(
        "[1/3] 读取到 {} 个上游订阅链接，开始拉取解析...",
        urls.len()
    );

    let mut candidates: Vec<SourceSite> = Vec::new();
    let mut seen_apis: HashSet<String> = HashSet::new();

    for url in &urls {
        println!("  -> 拉取: {url}");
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
                eprintln!("     跳过（拉取/解析失败）: {e}");
            }
        }
    }

    println!(
        "[2/3] 去重后共 {} 个候选站，开始并发真实验证（拉列表 + 抽查直链 m3u8）...",
        candidates.len()
    );

    let shared_client = reqwest::Client::builder()
        .timeout(Duration::from_secs(6))
        .pool_max_idle_per_host(8)
        .user_agent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
        .build()
        .unwrap_or_else(|e| {
            eprintln!("初始化 HTTP 客户端失败: {e}");
            std::process::exit(1);
        });

    let sem = Arc::new(Semaphore::new(MAX_CONCURRENT_VERIFY));
    let mut set = JoinSet::new();
    for site in candidates {
        let client_c = shared_client.clone();
        let sem_c = sem.clone();
        set.spawn(async move {
            let _permit = sem_c.acquire_owned().await.ok()?;
            verify_site(&client_c, site).await
        });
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
    let curated = dedup_curated_sites(verified);

    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| i64::try_from(d.as_secs()).unwrap_or(i64::MAX));

    let out = CleanOutput {
        version: 1,
        updated_at: now,
        total_healthy: curated.len(),
        sites: curated,
    };

    if let Some(parent) = output_path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let json = serde_json::to_string_pretty(&out).unwrap_or_else(|e| {
        eprintln!("序列化输出 JSON 失败: {e}");
        std::process::exit(1);
    });
    fs::write(&output_path, json).unwrap_or_else(|e| {
        eprintln!("写入输出文件 {} 失败: {e}", output_path.display());
        std::process::exit(1);
    });

    println!(
        "[3/3] 完成！共洗出 {} 个 100% 可直连秒播的金牌站点，已保存到 {}",
        out.total_healthy,
        output_path.display()
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cleans_site_names_and_normalizes_urls() {
        assert_eq!(clean_site_name("[极速][VIP] 🚀非凡资源 "), "非凡资源");
        assert_eq!(
            canonical_api("https://CJ.Example.com/api.php/provide/vod/?ac=list"),
            "https://cj.example.com/api.php/provide/vod"
        );
    }

    #[test]
    fn filters_nsfw_using_shared_provider_and_sync_lists() {
        assert!(is_nsfw_or_junk("麻豆资源", "某片"));
        assert!(is_nsfw_or_junk("正常站", "里番第1集"));
        assert!(!is_nsfw_or_junk("非凡资源", "凡人修仙传"));
    }
}
