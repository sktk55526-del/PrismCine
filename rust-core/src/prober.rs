use crate::models::{PlayLine, SourceSite};
use std::time::{Duration, Instant};
use tokio::task::JoinSet;

fn is_html_content_type(resp: &reqwest::Response) -> bool {
    resp.headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_ascii_lowercase().contains("text/html"))
        .unwrap_or(false)
}

async fn probe_url(client: &reqwest::Client, url: &str, reject_html: bool) -> (bool, Option<u32>) {
    let start = Instant::now();
    match client.head(url).send().await {
        Ok(resp) if resp.status().is_success() || resp.status().is_redirection() => {
            if reject_html && is_html_content_type(&resp) {
                return (false, None);
            }
            (true, Some(start.elapsed().as_millis() as u32))
        }
        Ok(_) => {
            // Fallback to lightweight GET if server rejects HEAD
            match client.get(url).header("Range", "bytes=0-1").send().await {
                Ok(r) if r.status().is_success() || r.status().as_u16() == 206 => {
                    if reject_html && is_html_content_type(&r) {
                        return (false, None);
                    }
                    (true, Some(start.elapsed().as_millis() as u32))
                }
                _ => (false, None),
            }
        }
        Err(_) => (false, None),
    }
}

/// Concurrently probes all configured sites and sorts healthy fastest sites first.
pub async fn probe_sites(sites: Vec<SourceSite>) -> Vec<SourceSite> {
    let Ok(client) = reqwest::Client::builder()
        .timeout(Duration::from_secs(4))
        .user_agent("CineDeck/0.1")
        .build()
    else {
        return sites;
    };

    let mut set = JoinSet::new();
    for mut site in sites {
        let c = client.clone();
        set.spawn(async move {
            let target = crate::web_crawler::probe_target(&site.api_url)
                .unwrap_or_else(|| site.api_url.clone());
            let (ok, ms) = probe_url(&c, &target, false).await;
            site.healthy = ok;
            site.latency_ms = ms;
            site
        });
    }

    let mut out = Vec::new();
    while let Some(res) = set.join_next().await {
        if let Ok(site) = res {
            out.push(site);
        }
    }

    out.sort_by(|a, b| match (a.healthy, b.healthy) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => a
            .latency_ms
            .unwrap_or(u32::MAX)
            .cmp(&b.latency_ms.unwrap_or(u32::MAX)),
    });
    out
}

/// Concurrently probes the first episode URL of each PlayLine and sorts fastest playable streams first.
/// Skips probing when there is only 1 line so movie details open instantly.
pub async fn probe_play_lines(lines: Vec<PlayLine>) -> Vec<PlayLine> {
    if lines.len() <= 1 {
        return lines;
    }
    let Ok(client) = reqwest::Client::builder()
        .timeout(Duration::from_millis(1500))
        .user_agent("CineDeck/0.1")
        .build()
    else {
        return lines;
    };

    let mut set = JoinSet::new();
    for mut line in lines {
        let c = client.clone();
        set.spawn(async move {
            if let Some(first) = line.episodes.first() {
                let (ok, ms) = probe_url(&c, &first.stream_url, true).await;
                line.healthy = ok;
                line.latency_ms = ms;
            }
            line
        });
    }

    let mut out = Vec::new();
    while let Some(res) = set.join_next().await {
        if let Ok(line) = res {
            out.push(line);
        }
    }

    out.sort_by(|a, b| match (a.healthy, b.healthy) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => a
            .latency_ms
            .unwrap_or(u32::MAX)
            .cmp(&b.latency_ms.unwrap_or(u32::MAX)),
    });
    out
}
