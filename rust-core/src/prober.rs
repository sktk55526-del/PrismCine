use crate::models::{PlayLine, SourceSite};
use std::cmp::Ordering;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use tokio::sync::Semaphore;
use tokio::task::JoinSet;

const MAX_CONCURRENT_PROBES: usize = 20;
static PROBE_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();

fn probe_client() -> Option<&'static reqwest::Client> {
    if let Some(c) = PROBE_CLIENT.get() {
        return Some(c);
    }
    let client = reqwest::Client::builder()
        .pool_max_idle_per_host(8)
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent("CineDeck/0.1")
        .build()
        .ok()?;
    let _ = PROBE_CLIENT.set(client);
    PROBE_CLIENT.get()
}

fn is_html_content_type(resp: &reqwest::Response) -> bool {
    resp.headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|s| s.to_ascii_lowercase().contains("text/html"))
}

fn elapsed_ms(start: Instant) -> u32 {
    u32::try_from(start.elapsed().as_millis()).unwrap_or(u32::MAX)
}

fn cmp_health_and_latency(
    a_healthy: bool,
    a_latency: Option<u32>,
    b_healthy: bool,
    b_latency: Option<u32>,
) -> Ordering {
    match (a_healthy, b_healthy) {
        (true, false) => Ordering::Less,
        (false, true) => Ordering::Greater,
        _ => a_latency
            .unwrap_or(u32::MAX)
            .cmp(&b_latency.unwrap_or(u32::MAX)),
    }
}

async fn probe_url(
    client: &reqwest::Client,
    url: &str,
    reject_html: bool,
    req_timeout: Duration,
) -> (bool, Option<u32>) {
    let start = Instant::now();
    match client.head(url).timeout(req_timeout).send().await {
        Ok(resp) if resp.status().is_success() || resp.status().is_redirection() => {
            if reject_html && is_html_content_type(&resp) {
                return (false, None);
            }
            (true, Some(elapsed_ms(start)))
        }
        Ok(_) => {
            // Fallback to lightweight GET if server rejects HEAD
            match client
                .get(url)
                .timeout(req_timeout)
                .header("Range", "bytes=0-1")
                .send()
                .await
            {
                Ok(r) if r.status().is_success() || r.status().as_u16() == 206 => {
                    if reject_html && is_html_content_type(&r) {
                        return (false, None);
                    }
                    (true, Some(elapsed_ms(start)))
                }
                _ => (false, None),
            }
        }
        Err(_) => (false, None),
    }
}

/// Concurrently probes all configured sites (bounded concurrency) and sorts healthy fastest sites first.
pub async fn probe_sites(sites: Vec<SourceSite>) -> Vec<SourceSite> {
    let Some(client) = probe_client() else {
        return sites;
    };

    let sem = Arc::new(Semaphore::new(MAX_CONCURRENT_PROBES));
    let mut set = JoinSet::new();
    for mut site in sites {
        let c = client.clone();
        let sem_c = sem.clone();
        set.spawn(async move {
            let Ok(_permit) = sem_c.acquire_owned().await else {
                return site;
            };
            let target = crate::web_crawler::probe_target(&site.api_url)
                .unwrap_or_else(|| site.api_url.clone());
            let (ok, ms) = probe_url(&c, &target, false, Duration::from_secs(4)).await;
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

    out.sort_by(|a, b| cmp_health_and_latency(a.healthy, a.latency_ms, b.healthy, b.latency_ms));
    out
}

/// Concurrently probes the first episode URL of each `PlayLine` and sorts fastest playable streams first.
/// Skips probing when there is only 1 line so movie details open instantly.
pub async fn probe_play_lines(lines: Vec<PlayLine>) -> Vec<PlayLine> {
    if lines.len() <= 1 {
        return lines;
    }
    let Some(client) = probe_client() else {
        return lines;
    };

    let sem = Arc::new(Semaphore::new(MAX_CONCURRENT_PROBES));
    let mut set = JoinSet::new();
    for mut line in lines {
        let c = client.clone();
        let sem_c = sem.clone();
        set.spawn(async move {
            let Ok(_permit) = sem_c.acquire_owned().await else {
                return line;
            };
            if let Some(first) = line.episodes.first() {
                let (ok, ms) =
                    probe_url(&c, &first.stream_url, true, Duration::from_millis(1500)).await;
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

    out.sort_by(|a, b| cmp_health_and_latency(a.healthy, a.latency_ms, b.healthy, b.latency_ms));
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sorts_healthy_fastest_sites_before_slow_and_unhealthy() {
        let mut sites = [
            SourceSite {
                key: "dead".into(),
                name: "Dead".into(),
                api_url: "https://dead.example".into(),
                enabled: true,
                latency_ms: Some(10),
                healthy: false,
            },
            SourceSite {
                key: "slow".into(),
                name: "Slow".into(),
                api_url: "https://slow.example".into(),
                enabled: true,
                latency_ms: Some(420),
                healthy: true,
            },
            SourceSite {
                key: "fast".into(),
                name: "Fast".into(),
                api_url: "https://fast.example".into(),
                enabled: true,
                latency_ms: Some(35),
                healthy: true,
            },
            SourceSite {
                key: "unknown".into(),
                name: "Unknown".into(),
                api_url: "https://unknown.example".into(),
                enabled: true,
                latency_ms: None,
                healthy: true,
            },
        ];

        sites.sort_by(|a, b| {
            cmp_health_and_latency(a.healthy, a.latency_ms, b.healthy, b.latency_ms)
        });

        let keys: Vec<&str> = sites.iter().map(|s| s.key.as_str()).collect();
        assert_eq!(keys, vec!["fast", "slow", "unknown", "dead"]);
    }
}
