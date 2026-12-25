pub mod config;
pub mod lan_server;
pub mod models;
pub mod prober;
pub mod provider;
pub mod storage;
pub mod web_crawler;

use crate::models::{
    AppConfig, CategoryItem, CoreError, MovieDetail, MovieSummary, SourceSite, WatchHistoryItem,
};
use crate::storage::Storage;
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::runtime::Runtime;
use tokio::sync::Semaphore;
use tokio::task::JoinSet;

uniffi::setup_scaffolding!();

const MAX_CONCURRENT_SEARCHES: usize = 24;

fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| i64::try_from(d.as_secs()).unwrap_or(i64::MAX))
}

#[derive(uniffi::Object)]
pub struct CineDeckEngine {
    rt: Runtime,
    storage: Arc<Storage>,
    sites: Arc<RwLock<Vec<SourceSite>>>,
}

#[uniffi::export]
impl CineDeckEngine {
    #[uniffi::constructor]
    pub fn new(db_path: String) -> Result<Arc<Self>, CoreError> {
        let rt = Runtime::new().map_err(|e| CoreError::Storage {
            msg: format!("Failed to start Tokio runtime: {e}"),
        })?;
        let storage = if db_path == ":memory:" {
            Arc::new(Storage::open_in_memory()?)
        } else {
            Arc::new(Storage::open(&db_path)?)
        };

        let saved_sites: Vec<SourceSite> = storage
            .get_setting("sites_json")?
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_default();

        Ok(Arc::new(Self {
            rt,
            storage,
            sites: Arc::new(RwLock::new(saved_sites)),
        }))
    }

    pub fn get_config(&self) -> Result<AppConfig, CoreError> {
        let subscription_url = self
            .storage
            .get_setting("subscription_url")?
            .unwrap_or_default();
        let glass_opacity = self
            .storage
            .get_setting("glass_opacity")?
            .and_then(|v| v.parse::<u8>().ok())
            .unwrap_or(44);
        let hw_decode = self
            .storage
            .get_setting("hw_decode")?
            .is_none_or(|v| v != "false");
        let skip_intro_sec = self
            .storage
            .get_setting("skip_intro_sec")?
            .and_then(|v| v.parse::<u32>().ok())
            .unwrap_or(90);
        let skip_outro_sec = self
            .storage
            .get_setting("skip_outro_sec")?
            .and_then(|v| v.parse::<u32>().ok())
            .unwrap_or(120);

        let sites = self
            .sites
            .read()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?
            .clone();

        Ok(AppConfig {
            subscription_url,
            sites,
            glass_opacity,
            hw_decode,
            skip_intro_sec,
            skip_outro_sec,
        })
    }

    pub fn save_ui_preferences(
        &self,
        glass_opacity: u8,
        hw_decode: bool,
        skip_intro_sec: u32,
        skip_outro_sec: u32,
    ) -> Result<(), CoreError> {
        self.storage
            .set_setting("glass_opacity", &glass_opacity.clamp(15, 85).to_string())?;
        self.storage
            .set_setting("hw_decode", if hw_decode { "true" } else { "false" })?;
        self.storage
            .set_setting("skip_intro_sec", &skip_intro_sec.to_string())?;
        self.storage
            .set_setting("skip_outro_sec", &skip_outro_sec.to_string())?;
        Ok(())
    }

    /// Loads a subscription JSON URL, probes all sites concurrently, and persists them.
    pub fn load_subscription(&self, url: String) -> Result<Vec<SourceSite>, CoreError> {
        let fetched = self.rt.block_on(config::fetch_subscription(&url))?;
        let probed = self.rt.block_on(prober::probe_sites(fetched));
        self.storage.set_setting("subscription_url", &url)?;
        let json =
            serde_json::to_string(&probed).map_err(|e| CoreError::Parse { msg: e.to_string() })?;
        self.storage.set_setting("sites_json", &json)?;

        let mut guard = self.sites.write().map_err(|e| CoreError::Storage {
            msg: format!("sites lock poisoned: {e}"),
        })?;
        guard.clone_from(&probed);
        Ok(probed)
    }

    /// Imports raw subscription JSON directly (handy for offline/default bundle testing).
    pub fn import_subscription_json(&self, raw_json: String) -> Result<Vec<SourceSite>, CoreError> {
        let parsed = config::parse_subscription_json(&raw_json)?;
        let json =
            serde_json::to_string(&parsed).map_err(|e| CoreError::Parse { msg: e.to_string() })?;
        self.storage.set_setting("sites_json", &json)?;
        let mut guard = self.sites.write().map_err(|e| CoreError::Storage {
            msg: format!("sites lock poisoned: {e}"),
        })?;
        guard.clone_from(&parsed);
        Ok(parsed)
    }

    /// Fetches dynamic categories directly from the active `MacCMS` site (`ac=list`).
    pub fn fetch_categories(
        &self,
        site_key: Option<String>,
    ) -> Result<Vec<CategoryItem>, CoreError> {
        let sites = self
            .sites
            .read()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?
            .clone();

        let target = match site_key {
            Some(k) => sites.into_iter().find(|s| s.key == k),
            None => sites.into_iter().find(|s| s.enabled && s.healthy),
        }
        .ok_or_else(|| CoreError::InvalidInput {
            msg: "No active source site configured".to_string(),
        })?;

        self.rt.block_on(provider::fetch_categories(&target))
    }

    /// Fetches movies from the fastest healthy site, optionally filtered by a real site `category_id`.
    pub fn fetch_category_feed(
        &self,
        site_key: Option<String>,
        category_id: Option<String>,
        page: u32,
    ) -> Result<Vec<MovieSummary>, CoreError> {
        let sites = self
            .sites
            .read()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?
            .clone();

        let target = match site_key {
            Some(k) => sites.into_iter().find(|s| s.key == k),
            None => sites.into_iter().find(|s| s.enabled && s.healthy),
        }
        .ok_or_else(|| CoreError::InvalidInput {
            msg: "No active source site configured".to_string(),
        })?;

        self.rt.block_on(provider::fetch_latest(
            &target,
            category_id.as_deref(),
            page,
        ))
    }

    /// Fetches latest movies from the fastest healthy site (or a specific `site_key`).
    pub fn fetch_home_feed(
        &self,
        site_key: Option<String>,
        page: u32,
    ) -> Result<Vec<MovieSummary>, CoreError> {
        self.fetch_category_feed(site_key, None, page)
    }

    /// Searches across all enabled sites concurrently (bounded concurrency) and merges results fastest-first.
    pub fn search_all(&self, keyword: String) -> Result<Vec<MovieSummary>, CoreError> {
        let kw = keyword.trim().to_string();
        if kw.is_empty() {
            return Ok(Vec::new());
        }
        let sites: Vec<SourceSite> = self
            .sites
            .read()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?
            .iter()
            .filter(|s| s.enabled)
            .cloned()
            .collect();

        Ok(self.rt.block_on(async move {
            let sem = Arc::new(Semaphore::new(MAX_CONCURRENT_SEARCHES));
            let mut set = JoinSet::new();
            for site in sites {
                let q = kw.clone();
                let sem_c = sem.clone();
                set.spawn(async move {
                    let Ok(_permit) = sem_c.acquire_owned().await else {
                        return Vec::new();
                    };
                    provider::search_site(&site, &q).await.unwrap_or_default()
                });
            }
            let mut merged = Vec::new();
            while let Some(res) = set.join_next().await {
                if let Ok(mut list) = res {
                    merged.append(&mut list);
                }
            }
            merged.sort_by_key(|m| m.latency_ms.unwrap_or(u32::MAX));
            merged
        }))
    }

    /// Fetches full movie detail and parses episodes immediately (no blocking probe delay).
    pub fn fetch_movie_detail(
        &self,
        site_key: String,
        movie_id: String,
    ) -> Result<MovieDetail, CoreError> {
        let site = self
            .sites
            .read()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?
            .iter()
            .find(|s| s.key == site_key)
            .cloned()
            .ok_or_else(|| CoreError::InvalidInput {
                msg: format!("Unknown site key: {site_key}"),
            })?;

        self.rt.block_on(provider::fetch_detail(&site, &movie_id))
    }

    pub fn save_watch_progress(&self, mut item: WatchHistoryItem) -> Result<(), CoreError> {
        if item.updated_at == 0 {
            item.updated_at = now_unix();
        }
        self.storage.upsert_history(&item)
    }

    pub fn get_watch_history(&self, limit: u32) -> Result<Vec<WatchHistoryItem>, CoreError> {
        self.storage.list_history(limit.max(1))
    }

    pub fn toggle_favorite(&self, movie: MovieSummary) -> Result<bool, CoreError> {
        self.storage.toggle_favorite(&movie, now_unix())
    }

    pub fn get_favorites(&self) -> Result<Vec<MovieSummary>, CoreError> {
        self.storage.list_favorites()
    }

    /// Starts the TV LAN QR push server on the given port (e.g. 9977).
    pub fn start_tv_push_server(&self, port: u16) -> Result<u16, CoreError> {
        let storage = self.storage.clone();
        let cb = Arc::new(move |url: String| {
            let _ = storage.set_setting("subscription_url", &url);
        });
        self.rt
            .block_on(lan_server::start_lan_push_server(port, cb))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_maccms_play_lines_and_episodes() {
        let from = "极速主线$$$蓝光备用";
        let url = "第01集$https://cdn.example.com/1.m3u8#第02集$https://cdn.example.com/2.m3u8$$$4K原画$https://bak.example.com/4k.m3u8";
        let lines = provider::parse_play_lines(from, url);
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].name, "极速主线");
        assert_eq!(lines[0].episodes.len(), 2);
        assert_eq!(lines[0].episodes[1].title, "第02集");
        assert_eq!(lines[1].name, "蓝光备用");
        assert_eq!(
            lines[1].episodes[0].stream_url,
            "https://bak.example.com/4k.m3u8"
        );
    }

    #[test]
    fn parses_tvbox_json_with_comments_and_skips_jar_spiders() {
        let raw_tvbox = r#"
        // TVBox 订阅注释测试
        {
            "spider": "./fan.jar;md5;1234",
            "sites": [
                {
                    "key": "csp_demo",
                    "name": "爬虫源(跳过)",
                    "type": 3,
                    "api": "csp_Douban"
                },
                {
                    "key": "vod_1",
                    "name": "极速资源",
                    "type": 1,
                    /* 块级注释测试 */
                    "api": "https://cj.example.com/api.php/provide/vod/"
                }
            ]
        }"#;
        let sites = config::parse_subscription_json(raw_tvbox).expect("tvbox parse");
        assert_eq!(sites.len(), 1);
        assert_eq!(sites[0].key, "vod_1");
        assert_eq!(
            sites[0].api_url,
            "https://cj.example.com/api.php/provide/vod/"
        );
    }

    #[test]
    fn detects_tvbox_multi_repo_urls() {
        let multi = r#"{"urls":[{"name":"主仓","url":"https://tv.example.com/main.json"}]}"#;
        let first = config::extract_multi_repo_first_url(multi);
        assert_eq!(first.as_deref(), Some("https://tv.example.com/main.json"));
    }

    #[test]
    fn sqlite_history_favorites_and_subscription_import_work() {
        let engine = CineDeckEngine::new(":memory:".to_string()).expect("engine init");
        let raw_sub = r#"{"sites":[{"key":"main","name":"极速主线","api":"https://example.com/api.php/provide/vod/"}]}"#;
        let sites = engine
            .import_subscription_json(raw_sub.to_string())
            .expect("import");
        assert_eq!(sites.len(), 1);
        assert_eq!(sites[0].name, "极速主线");

        engine
            .save_ui_preferences(52, true, 90, 120)
            .expect("prefs");
        let cfg = engine.get_config().expect("cfg");
        assert_eq!(cfg.glass_opacity, 52);
        assert!(cfg.hw_decode);

        engine
            .save_watch_progress(WatchHistoryItem {
                movie_id: "42".into(),
                site_key: "main".into(),
                title: "三体".into(),
                poster_url: String::new(),
                episode_index: 7,
                episode_title: "第07集".into(),
                position_sec: 1694,
                duration_sec: 2700,
                updated_at: 1_700_000_000,
            })
            .expect("save history");

        let history = engine.get_watch_history(10).expect("list history");
        assert_eq!(history.len(), 1);
        assert_eq!(history[0].episode_index, 7);
        assert_eq!(history[0].position_sec, 1694);

        let fav_added = engine
            .toggle_favorite(MovieSummary {
                id: "42".into(),
                site_key: "main".into(),
                site_name: "极速主线".into(),
                title: "三体".into(),
                poster_url: String::new(),
                year: "2023".into(),
                category: "剧集".into(),
                quality: "4K HDR".into(),
                remarks: "全30集".into(),
                description: String::new(),
                lines: Vec::new(),
                latency_ms: Some(29),
            })
            .expect("fav");
        assert!(fav_added);
        assert_eq!(engine.get_favorites().expect("favs").len(), 1);
    }

    #[test]
    fn parses_tvbox_json_with_trailing_commas_and_broken_sibling_sections() {
        let dirty = r#"
        {
          // 常见手写 TVBox 尾逗号 + 其他区块语法损坏
          "sites": [
            {"key":"ok1","name":"直连站1","type":1,"api":"https://a.example/api.php/provide/vod/",},
            {"key":"jar1","name":"爬虫站","type":3,"api":"csp_Test"},
            {"key":"ok2","name":"直连站2","type":"1","api":"https://b.example/api.php/provide/vod/"},
          ],
          "lives": [ broken_unquoted_token ]
        }
        "#;
        let sites = config::parse_subscription_json(dirty).expect("resilient parse");
        assert_eq!(sites.len(), 2);
        assert_eq!(sites[0].key, "ok1");
        assert_eq!(sites[1].key, "ok2");
    }

    #[test]
    fn runtime_family_safety_filter_blocks_nsfw_and_keeps_mainstream() {
        assert!(provider::is_blocked_category("伦理片"));
        assert!(provider::is_blocked_category("里番动漫"));
        assert!(provider::is_blocked_category("擦边短剧"));
        assert!(provider::is_blocked_category("福利视频"));
        assert!(provider::is_blocked_category("AV"));
        assert!(!provider::is_blocked_category("电影"));
        assert!(!provider::is_blocked_category("国产剧"));
        assert!(!provider::is_blocked_category("日本动漫"));
        assert!(!provider::is_blocked_category("纪录片"));

        assert!(provider::is_blocked_movie("某片", "伦理片"));
        assert!(provider::is_blocked_movie("某里番第1集", "动漫"));
        assert!(!provider::is_blocked_movie(
            "Avatar: The Way of Water",
            "科幻片"
        ));
        assert!(!provider::is_blocked_movie("鬼灭之刃 柱训练篇", "日本动漫"));
        assert!(!provider::is_blocked_movie("色·戒", "剧情片"));
    }
}
