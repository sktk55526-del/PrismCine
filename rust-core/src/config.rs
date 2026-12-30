use crate::models::{CoreError, SourceSite};
use serde::Deserialize;
use std::sync::OnceLock;
use std::time::Duration;

static SUB_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();

fn subscription_client() -> Result<&'static reqwest::Client, CoreError> {
    if let Some(c) = SUB_CLIENT.get() {
        return Ok(c);
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(12))
        .pool_max_idle_per_host(4)
        .user_agent("okhttp/4.12.0")
        .build()
        .map_err(|e| CoreError::Network { msg: e.to_string() })?;
    let _ = SUB_CLIENT.set(client);
    SUB_CLIENT.get().ok_or_else(|| CoreError::Network {
        msg: "Subscription HTTP client initialization failed".to_string(),
    })
}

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

/// Strips `//` and `/* ... */` comments commonly found in `TVBox` configs while preserving `http://` / `https://` inside strings,
/// extracts the outer JSON object slice, and removes trailing commas before `}` or `]` without intermediate `Vec<char>` copies.
#[must_use]
pub fn strip_json_comments(input: &str) -> String {
    let mut no_comments = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    let mut in_string = false;
    let mut escaped = false;

    while let Some(c) = chars.next() {
        if in_string {
            no_comments.push(c);
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == '"' {
                in_string = false;
            }
            continue;
        }

        if c == '"' {
            in_string = true;
            no_comments.push(c);
            continue;
        }

        if c == '/' {
            match chars.peek().copied() {
                Some('/') => {
                    chars.next();
                    for n in chars.by_ref() {
                        if n == '\n' {
                            break;
                        }
                    }
                    continue;
                }
                Some('*') => {
                    chars.next();
                    while let Some(n) = chars.next() {
                        if n == '*' && chars.peek() == Some(&'/') {
                            chars.next();
                            break;
                        }
                    }
                    continue;
                }
                _ => {}
            }
        }

        no_comments.push(c);
    }

    // Extract clean JSON object slice in case TVBox config has a fake image header prefix
    let sliced = match (no_comments.find('{'), no_comments.rfind('}')) {
        (Some(start), Some(end)) if start < end => &no_comments[start..=end],
        _ => &no_comments,
    };

    // Strip trailing commas before `}` or `]` in a single streaming pass
    let mut final_out = String::with_capacity(sliced.len());
    let mut in_str = false;
    let mut esc = false;

    for (idx, ch) in sliced.char_indices() {
        if in_str {
            final_out.push(ch);
            if esc {
                esc = false;
            } else if ch == '\\' {
                esc = true;
            } else if ch == '"' {
                in_str = false;
            }
            continue;
        }
        if ch == '"' {
            in_str = true;
            final_out.push(ch);
            continue;
        }
        if ch == ',' {
            let next_non_ws = sliced[idx + 1..]
                .chars()
                .find(|next_c| !next_c.is_whitespace());
            if matches!(next_non_ws, Some('}' | ']')) {
                continue;
            }
        }
        final_out.push(ch);
    }

    final_out
}

fn parse_site_value(val: &serde_json::Value, idx: usize) -> Option<SourceSite> {
    let obj = val.as_object()?;
    let mut api = obj
        .get("api")
        .or_else(|| obj.get("api_url"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();

    // Support Rust native web crawler rule sites (`"rule": { ... }` or `api: "webrule://..."`)
    if let Some(rule_val) = obj.get("rule") {
        if rule_val.is_object() {
            if let Ok(compact) = serde_json::to_string(rule_val) {
                api = format!("{}{compact}", crate::web_crawler::WEBRULE_PREFIX);
            }
        }
    }

    let is_web_rule = crate::web_crawler::is_web_rule(&api);
    if !is_web_rule && !api.starts_with("http://") && !api.starts_with("https://") {
        return None;
    }
    let site_type = obj.get("type").and_then(|v| {
        v.as_i64()
            .or_else(|| v.as_str().and_then(|s| s.trim().parse::<i64>().ok()))
    });
    // Skip XML-only (type=0) or /at/xml endpoints
    if !is_web_rule && (matches!(site_type, Some(0)) || api.contains("/at/xml")) {
        return None;
    }
    // Skip type=3 spider/js/jar entries unless api is clearly a direct VOD endpoint
    if !is_web_rule && matches!(site_type, Some(3)) && !api.contains("provide/vod") {
        return None;
    }

    let key = obj
        .get("key")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map_or_else(|| format!("site_{}", idx + 1), str::to_string);
    let name = obj
        .get("name")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map_or_else(|| key.clone(), str::to_string);

    Some(SourceSite {
        key,
        name,
        api_url: api,
        enabled: true,
        latency_ms: None,
        healthy: true,
    })
}

/// Fallback extractor: scans balanced `{ ... }` objects inside `"sites": [...]` individually
/// so a syntax error elsewhere in a hand-edited `TVBox` config does not break valid sites.
fn extract_sites_resilient(cleaned: &str) -> Vec<SourceSite> {
    let mut sites = Vec::new();
    let Some(sites_pos) = cleaned.find("\"sites\"") else {
        return sites;
    };
    let rest = &cleaned[sites_pos..];
    let Some(arr_start) = rest.find('[') else {
        return sites;
    };
    let bytes = &rest.as_bytes()[arr_start..];
    let mut i = 1usize;
    let mut in_str = false;
    let mut esc = false;
    let mut obj_start: Option<usize> = None;
    let mut depth = 0usize;

    while i < bytes.len() {
        let b = bytes[i];
        if in_str {
            if esc {
                esc = false;
            } else if b == b'\\' {
                esc = true;
            } else if b == b'"' {
                in_str = false;
            }
            i += 1;
            continue;
        }
        match b {
            b'"' => in_str = true,
            b'{' => {
                if depth == 0 {
                    obj_start = Some(i);
                }
                depth += 1;
            }
            b'}' => {
                if depth == 0 {
                    obj_start = None;
                } else {
                    depth -= 1;
                    if depth == 0 {
                        if let Some(start) = obj_start.take() {
                            if let Ok(slice) = std::str::from_utf8(&bytes[start..=i]) {
                                if let Ok(val) = serde_json::from_str::<serde_json::Value>(slice) {
                                    if let Some(site) = parse_site_value(&val, sites.len()) {
                                        sites.push(site);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            b']' if depth == 0 => break,
            _ => {}
        }
        i += 1;
    }
    sites
}

/// Parses a `TVBox` (`sites: [...]`) or `MoonTV`/`LunaTV`/`LibreTV` (`api_site: {...}`) subscription JSON
/// into HTTP-compatible `SourceSite` entries. Automatically skips JAR/Spider-only sites (`csp_*`).
pub fn parse_subscription_json(raw: &str) -> Result<Vec<SourceSite>, CoreError> {
    let cleaned = strip_json_comments(raw);
    if let Ok(root) = serde_json::from_str::<serde_json::Value>(&cleaned) {
        let mut sites = Vec::new();
        if let Some(arr) = root
            .get("sites")
            .and_then(|v| v.as_array())
            .or_else(|| root.as_array())
        {
            sites.extend(
                arr.iter()
                    .enumerate()
                    .filter_map(|(idx, v)| parse_site_value(v, idx)),
            );
        }
        if let Some(map) = root.get("api_site").and_then(|v| v.as_object()) {
            for (k, v) in map {
                if let Some(obj) = v.as_object() {
                    let api = obj
                        .get("api")
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .trim()
                        .to_string();
                    if (!api.starts_with("http://") && !api.starts_with("https://"))
                        || api.contains("/at/xml")
                    {
                        continue;
                    }
                    let raw_name = obj
                        .get("name")
                        .and_then(|x| x.as_str())
                        .unwrap_or(k)
                        .trim()
                        .trim_start_matches(|c: char| !c.is_alphanumeric() && (c as u32) > 0x1_F000)
                        .trim_matches(|c: char| c == '-' || c == ' ')
                        .to_string();
                    let name = if raw_name.is_empty() {
                        k.clone()
                    } else {
                        raw_name
                    };
                    sites.push(SourceSite {
                        key: k.clone(),
                        name,
                        api_url: api,
                        enabled: true,
                        latency_ms: None,
                        healthy: true,
                    });
                }
            }
        }
        if !sites.is_empty() {
            return Ok(sites);
        }
    }

    let fallback = extract_sites_resilient(&cleaned);
    if !fallback.is_empty() {
        return Ok(fallback);
    }

    Err(CoreError::Parse {
        msg: "Invalid TVBox/MoonTV subscription JSON".to_string(),
    })
}

/// Checks if a `TVBox` config is a "multi-repo" (多仓 `{"urls":[...]}`) and returns the first valid child URL.
#[must_use]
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
    let client = subscription_client()?;

    let body = client
        .get(url)
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(|e| CoreError::Network {
            msg: format!("fetch subscription ({url}): {e}"),
        })?
        .text()
        .await
        .map_err(|e| CoreError::Network {
            msg: format!("read subscription ({url}): {e}"),
        })?;

    if let Ok(sites) = parse_subscription_json(&body) {
        if !sites.is_empty() {
            return Ok(sites);
        }
    }

    if let Some(child_url) = extract_multi_repo_first_url(&body) {
        let child_body = client
            .get(&child_url)
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|e| CoreError::Network {
                msg: format!("fetch multi-repo child ({child_url}): {e}"),
            })?
            .text()
            .await
            .map_err(|e| CoreError::Network {
                msg: format!("read multi-repo child ({child_url}): {e}"),
            })?;
        return parse_subscription_json(&child_body);
    }

    Err(CoreError::Parse {
        msg: "未在该 TVBox 订阅中找到兼容的 HTTP 影视接口站点（部分纯 JAR 爬虫源暂不支持）"
            .to_string(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_sites_resilient_survives_stray_closing_brace() {
        let broken = r#"{
            "sites": [
                },
                {"key": "ok_after_stray", "name": "劫后余生站", "type": 1, "api": "https://ok.example/api.php/provide/vod/"}
            ],
            "junk": unquoted_broken
        }"#;
        let sites = parse_subscription_json(broken).expect("resilient fallback");
        assert_eq!(sites.len(), 1);
        assert_eq!(sites[0].key, "ok_after_stray");
    }
}
