use crate::models::{CoreError, SourceSite};
use serde::Deserialize;
use std::time::Duration;

#[derive(Debug, Deserialize)]
struct TvBoxMultiRepo {
    #[serde(default)]
    urls: Vec<TvBoxRepoEntry>,
}

#[derive(Debug, Deserialize)]
struct TvBoxRepoEntry {
    #[serde(default)]
    url: String,
}

#[derive(Debug, Deserialize)]
struct SubscriptionPayload {
    #[serde(default)]
    sites: Vec<RawSite>,
}

#[derive(Debug, Deserialize)]
struct RawSite {
    #[serde(default)]
    key: String,
    #[serde(default)]
    name: String,
    #[serde(default, rename = "type")]
    site_type: Option<i32>,
    #[serde(default, alias = "api")]
    api_url: String,
}

/// Strips `//` and `/* ... */` comments commonly found in TVBox configs while preserving `http://` / `https://` inside strings.
pub fn strip_json_comments(input: &str) -> String {
    let chars: Vec<char> = input.chars().collect();
    let len = chars.len();
    let mut out = String::with_capacity(len);
    let mut i = 0;
    let mut in_string = false;
    let mut escaped = false;

    while i < len {
        let c = chars[i];
        if in_string {
            out.push(c);
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == '"' {
                in_string = false;
            }
            i += 1;
            continue;
        }

        if c == '"' {
            in_string = true;
            out.push(c);
            i += 1;
            continue;
        }

        // Single-line comment //
        if c == '/' && i + 1 < len && chars[i + 1] == '/' {
            i += 2;
            while i < len && chars[i] != '\n' {
                i += 1;
            }
            continue;
        }

        // Block comment /* ... */
        if c == '/' && i + 1 < len && chars[i + 1] == '*' {
            i += 2;
            while i + 1 < len && !(chars[i] == '*' && chars[i + 1] == '/') {
                i += 1;
            }
            i = (i + 2).min(len);
            continue;
        }

        out.push(c);
        i += 1;
    }

    // Extract clean JSON object slice in case TVBox config has a fake image header prefix
    if let (Some(start), Some(end)) = (out.find('{'), out.rfind('}')) {
        if start < end {
            return out[start..=end].to_string();
        }
    }
    out
}

/// Parses a TVBox or CineDeck subscription JSON string into HTTP-compatible `SourceSite` entries.
/// Automatically skips JAR/Spider-only sites (`csp_*`) that require Android DexClassLoader.
pub fn parse_subscription_json(raw: &str) -> Result<Vec<SourceSite>, CoreError> {
    let cleaned = strip_json_comments(raw);
    let payload: SubscriptionPayload =
        serde_json::from_str(&cleaned).map_err(|e| CoreError::Parse {
            msg: format!("Invalid TVBox/subscription JSON: {}", e),
        })?;

    let mut sites = Vec::new();
    for (idx, s) in payload.sites.into_iter().enumerate() {
        let api = s.api_url.trim().to_string();
        // Keep HTTP/HTTPS JSON VOD APIs (type=1). Convert /at/xml/ or skip type=0 XML-only entries.
        if !api.starts_with("http://") && !api.starts_with("https://") {
            continue;
        }
        if matches!(s.site_type, Some(0)) || api.contains("/at/xml") {
            continue;
        }
        // Skip type=3 spider/js/jar entries unless api is clearly a direct VOD endpoint
        if matches!(s.site_type, Some(3)) && !api.contains("provide/vod") {
            continue;
        }

        let key = if s.key.trim().is_empty() {
            format!("site_{}", idx + 1)
        } else {
            s.key.trim().to_string()
        };
        let name = if s.name.trim().is_empty() {
            key.clone()
        } else {
            s.name.trim().to_string()
        };
        sites.push(SourceSite {
            key,
            name,
            api_url: api,
            enabled: true,
            latency_ms: None,
            healthy: true,
        });
    }
    Ok(sites)
}

/// Checks if a TVBox config is a "multi-repo" (多仓 `{"urls":[...]}`) and returns the first valid child URL.
pub fn extract_multi_repo_first_url(raw: &str) -> Option<String> {
    let cleaned = strip_json_comments(raw);
    let multi: TvBoxMultiRepo = serde_json::from_str(&cleaned).ok()?;
    multi
        .urls
        .into_iter()
        .map(|u| u.url.trim().to_string())
        .find(|u| u.starts_with("http://") || u.starts_with("https://"))
}

pub async fn fetch_subscription(url: &str) -> Result<Vec<SourceSite>, CoreError> {
    if !url.starts_with("http://") && !url.starts_with("https://") {
        return Err(CoreError::InvalidInput {
            msg: "Subscription URL must start with http:// or https://".to_string(),
        });
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(12))
        .user_agent("okhttp/4.12.0")
        .build()
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;

    let body = client
        .get(url)
        .send()
        .await
        .map_err(|e| CoreError::Network { msg: e.to_string() })?
        .text()
        .await
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;

    // First try direct sites parsing
    if let Ok(sites) = parse_subscription_json(&body) {
        if !sites.is_empty() {
            return Ok(sites);
        }
    }

    // Fallback: if this is a TVBox multi-repo (多仓), follow the first repo URL automatically
    if let Some(child_url) = extract_multi_repo_first_url(&body) {
        let child_body = client
            .get(&child_url)
            .send()
            .await
            .map_err(|e| CoreError::Network { msg: e.to_string() })?
            .text()
            .await
            .map_err(|e| CoreError::Network { msg: e.to_string() })?;
        return parse_subscription_json(&child_body);
    }

    Err(CoreError::Parse {
        msg: "未在该 TVBox 订阅中找到兼容的 HTTP 影视接口站点（部分纯 JAR 爬虫源暂不支持）".to_string(),
    })
}
