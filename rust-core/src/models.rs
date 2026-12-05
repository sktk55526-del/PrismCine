use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct SourceSite {
    pub key: String,
    pub name: String,
    pub api_url: String,
    pub enabled: bool,
    pub latency_ms: Option<u32>,
    pub healthy: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AppConfig {
    pub subscription_url: String,
    pub sites: Vec<SourceSite>,
    pub glass_opacity: u8,
    pub hw_decode: bool,
    pub skip_intro_sec: u32,
    pub skip_outro_sec: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct CategoryItem {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct MovieSummary {
    pub id: String,
    pub site_key: String,
    pub site_name: String,
    pub title: String,
    pub poster_url: String,
    pub year: String,
    pub category: String,
    pub quality: String,
    pub remarks: String,
    pub description: String,
    pub lines: Vec<PlayLine>,
    pub latency_ms: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct Episode {
    pub index: u32,
    pub title: String,
    pub stream_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct PlayLine {
    pub name: String,
    pub episodes: Vec<Episode>,
    pub latency_ms: Option<u32>,
    pub healthy: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct MovieDetail {
    pub id: String,
    pub site_key: String,
    pub title: String,
    pub poster_url: String,
    pub year: String,
    pub area: String,
    pub category: String,
    pub quality: String,
    pub description: String,
    pub lines: Vec<PlayLine>,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct WatchHistoryItem {
    pub movie_id: String,
    pub site_key: String,
    pub title: String,
    pub poster_url: String,
    pub episode_index: u32,
    pub episode_title: String,
    pub position_sec: u64,
    pub duration_sec: u64,
    pub updated_at: i64,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    #[error("Network error: {msg}")]
    Network { msg: String },
    #[error("Parse error: {msg}")]
    Parse { msg: String },
    #[error("Storage error: {msg}")]
    Storage { msg: String },
    #[error("Invalid input: {msg}")]
    InvalidInput { msg: String },
}
