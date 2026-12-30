use crate::models::{CoreError, MovieSummary, WatchHistoryItem};
use rusqlite::{params, Connection, OptionalExtension};
use std::path::Path;
use std::sync::Mutex;

pub struct Storage {
    conn: Mutex<Connection>,
}

impl Storage {
    pub fn open<P: AsRef<Path>>(db_path: P) -> Result<Self, CoreError> {
        let path = db_path.as_ref();
        let conn = Connection::open(path).map_err(|e| CoreError::Storage {
            msg: format!("open sqlite ({}): {e}", path.display()),
        })?;
        let storage = Self {
            conn: Mutex::new(conn),
        };
        storage.init_tables()?;
        Ok(storage)
    }

    pub fn open_in_memory() -> Result<Self, CoreError> {
        let conn =
            Connection::open_in_memory().map_err(|e| CoreError::Storage { msg: e.to_string() })?;
        let storage = Self {
            conn: Mutex::new(conn),
        };
        storage.init_tables()?;
        Ok(storage)
    }

    fn init_tables(&self) -> Result<(), CoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| CoreError::Storage { msg: e.to_string() })?;
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA busy_timeout = 5000;

            CREATE TABLE IF NOT EXISTS kv_settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS watch_history (
                movie_id TEXT NOT NULL,
                site_key TEXT NOT NULL,
                title TEXT NOT NULL,
                poster_url TEXT NOT NULL,
                episode_index INTEGER NOT NULL,
                episode_title TEXT NOT NULL,
                position_sec INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (movie_id, site_key)
            );

            CREATE TABLE IF NOT EXISTS favorites (
                movie_id TEXT NOT NULL,
                site_key TEXT NOT NULL,
                site_name TEXT NOT NULL,
                title TEXT NOT NULL,
                poster_url TEXT NOT NULL,
                year TEXT NOT NULL,
                category TEXT NOT NULL,
                quality TEXT NOT NULL,
                remarks TEXT NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (movie_id, site_key)
            );
            ",
        )
        .map_err(|e| CoreError::Storage { msg: e.to_string() })?;
        Ok(())
    }

    pub fn set_setting(&self, key: &str, value: &str) -> Result<(), CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("set_setting({key}) lock: {e}"),
        })?;
        let mut stmt = conn
            .prepare_cached(
                "INSERT INTO kv_settings (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            )
            .map_err(|e| CoreError::Storage {
                msg: format!("set_setting({key}) prepare: {e}"),
            })?;
        stmt.execute(params![key, value])
            .map_err(|e| CoreError::Storage {
                msg: format!("set_setting({key}) exec: {e}"),
            })?;
        Ok(())
    }

    pub fn set_settings_batch(&self, pairs: &[(&str, &str)]) -> Result<(), CoreError> {
        if pairs.is_empty() {
            return Ok(());
        }
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("set_settings_batch lock: {e}"),
        })?;
        let tx = conn
            .unchecked_transaction()
            .map_err(|e| CoreError::Storage {
                msg: format!("set_settings_batch begin tx: {e}"),
            })?;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO kv_settings (key, value) VALUES (?1, ?2)
                     ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                )
                .map_err(|e| CoreError::Storage {
                    msg: format!("set_settings_batch prepare: {e}"),
                })?;
            for &(key, value) in pairs {
                stmt.execute(params![key, value])
                    .map_err(|e| CoreError::Storage {
                        msg: format!("set_settings_batch({key}) exec: {e}"),
                    })?;
            }
        }
        tx.commit().map_err(|e| CoreError::Storage {
            msg: format!("set_settings_batch commit: {e}"),
        })?;
        Ok(())
    }

    pub fn get_setting(&self, key: &str) -> Result<Option<String>, CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("get_setting({key}) lock: {e}"),
        })?;
        let mut stmt = conn
            .prepare_cached("SELECT value FROM kv_settings WHERE key = ?1")
            .map_err(|e| CoreError::Storage {
                msg: format!("get_setting({key}) prepare: {e}"),
            })?;
        stmt.query_row(params![key], |row| row.get(0))
            .optional()
            .map_err(|e| CoreError::Storage {
                msg: format!("get_setting({key}) query: {e}"),
            })
    }

    pub fn upsert_history(&self, item: &WatchHistoryItem) -> Result<(), CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("upsert_history({}) lock: {e}", item.movie_id),
        })?;
        let pos_i64 = i64::try_from(item.position_sec).unwrap_or(i64::MAX);
        let dur_i64 = i64::try_from(item.duration_sec).unwrap_or(i64::MAX);
        let mut stmt = conn
            .prepare_cached(
                "INSERT INTO watch_history (
                    movie_id, site_key, title, poster_url,
                    episode_index, episode_title, position_sec, duration_sec, updated_at
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                 ON CONFLICT(movie_id, site_key) DO UPDATE SET
                    title = excluded.title,
                    poster_url = excluded.poster_url,
                    episode_index = excluded.episode_index,
                    episode_title = excluded.episode_title,
                    position_sec = excluded.position_sec,
                    duration_sec = excluded.duration_sec,
                    updated_at = excluded.updated_at",
            )
            .map_err(|e| CoreError::Storage {
                msg: format!("upsert_history({}) prepare: {e}", item.movie_id),
            })?;
        stmt.execute(params![
            item.movie_id,
            item.site_key,
            item.title,
            item.poster_url,
            item.episode_index,
            item.episode_title,
            pos_i64,
            dur_i64,
            item.updated_at
        ])
        .map_err(|e| CoreError::Storage {
            msg: format!("upsert_history({}) exec: {e}", item.movie_id),
        })?;
        Ok(())
    }

    pub fn list_history(&self, limit: u32) -> Result<Vec<WatchHistoryItem>, CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("list_history lock: {e}"),
        })?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT movie_id, site_key, title, poster_url, episode_index,
                        episode_title, position_sec, duration_sec, updated_at
                 FROM watch_history
                 ORDER BY updated_at DESC
                 LIMIT ?1",
            )
            .map_err(|e| CoreError::Storage {
                msg: format!("list_history prepare: {e}"),
            })?;
        let rows = stmt
            .query_map(params![limit], |row| {
                let raw_pos: i64 = row.get(6)?;
                let raw_dur: i64 = row.get(7)?;
                Ok(WatchHistoryItem {
                    movie_id: row.get(0)?,
                    site_key: row.get(1)?,
                    title: row.get(2)?,
                    poster_url: row.get(3)?,
                    episode_index: row.get(4)?,
                    episode_title: row.get(5)?,
                    position_sec: u64::try_from(raw_pos).unwrap_or(0),
                    duration_sec: u64::try_from(raw_dur).unwrap_or(0),
                    updated_at: row.get(8)?,
                })
            })
            .map_err(|e| CoreError::Storage {
                msg: format!("list_history query: {e}"),
            })?;

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| CoreError::Storage {
                msg: format!("list_history row: {e}"),
            })?);
        }
        Ok(out)
    }

    pub fn toggle_favorite(&self, movie: &MovieSummary, now: i64) -> Result<bool, CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("toggle_favorite({}) lock: {e}", movie.id),
        })?;
        let mut del_stmt = conn
            .prepare_cached("DELETE FROM favorites WHERE movie_id = ?1 AND site_key = ?2")
            .map_err(|e| CoreError::Storage {
                msg: format!("toggle_favorite({}) delete prepare: {e}", movie.id),
            })?;
        let deleted = del_stmt
            .execute(params![movie.id, movie.site_key])
            .map_err(|e| CoreError::Storage {
                msg: format!("toggle_favorite({}) delete exec: {e}", movie.id),
            })?;

        if deleted > 0 {
            return Ok(false);
        }

        let mut ins_stmt = conn
            .prepare_cached(
                "INSERT INTO favorites (
                    movie_id, site_key, site_name, title, poster_url,
                    year, category, quality, remarks, added_at
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
            )
            .map_err(|e| CoreError::Storage {
                msg: format!("toggle_favorite({}) insert prepare: {e}", movie.id),
            })?;
        ins_stmt
            .execute(params![
                movie.id,
                movie.site_key,
                movie.site_name,
                movie.title,
                movie.poster_url,
                movie.year,
                movie.category,
                movie.quality,
                movie.remarks,
                now
            ])
            .map_err(|e| CoreError::Storage {
                msg: format!("toggle_favorite({}) insert exec: {e}", movie.id),
            })?;
        Ok(true)
    }

    pub fn list_favorites(&self) -> Result<Vec<MovieSummary>, CoreError> {
        let conn = self.conn.lock().map_err(|e| CoreError::Storage {
            msg: format!("list_favorites lock: {e}"),
        })?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT movie_id, site_key, site_name, title, poster_url,
                        year, category, quality, remarks
                 FROM favorites
                 ORDER BY added_at DESC",
            )
            .map_err(|e| CoreError::Storage {
                msg: format!("list_favorites prepare: {e}"),
            })?;

        let rows = stmt
            .query_map([], |row| {
                Ok(MovieSummary {
                    id: row.get(0)?,
                    site_key: row.get(1)?,
                    site_name: row.get(2)?,
                    title: row.get(3)?,
                    poster_url: row.get(4)?,
                    year: row.get(5)?,
                    category: row.get(6)?,
                    quality: row.get(7)?,
                    remarks: row.get(8)?,
                    description: String::new(),
                    lines: Vec::new(),
                    latency_ms: None,
                })
            })
            .map_err(|e| CoreError::Storage {
                msg: format!("list_favorites query: {e}"),
            })?;

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| CoreError::Storage {
                msg: format!("list_favorites row: {e}"),
            })?);
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn get_setting_missing_and_toggle_favorite_roundtrip() {
        let storage = Storage::open_in_memory().expect("open in memory");
        assert_eq!(storage.get_setting("missing_key").expect("get"), None);
        storage
            .set_setting("k1", "v1")
            .expect("set setting first time");
        storage
            .set_setting("k1", "v2")
            .expect("update existing setting");
        assert_eq!(
            storage.get_setting("k1").expect("get updated").as_deref(),
            Some("v2")
        );

        storage
            .set_settings_batch(&[("b1", "10"), ("b2", "true")])
            .expect("batch set");
        assert_eq!(
            storage.get_setting("b1").expect("b1").as_deref(),
            Some("10")
        );
        assert_eq!(
            storage.get_setting("b2").expect("b2").as_deref(),
            Some("true")
        );

        let movie = MovieSummary {
            id: "100".into(),
            site_key: "main".into(),
            site_name: "主源".into(),
            title: "流浪地球".into(),
            poster_url: String::new(),
            year: "2023".into(),
            category: "科幻".into(),
            quality: "4K".into(),
            remarks: String::new(),
            description: String::new(),
            lines: Vec::new(),
            latency_ms: None,
        };
        assert!(storage.toggle_favorite(&movie, 10).expect("add fav"));
        assert_eq!(storage.list_favorites().expect("list").len(), 1);
        assert!(!storage.toggle_favorite(&movie, 20).expect("remove fav"));
        assert!(storage.list_favorites().expect("list empty").is_empty());
    }
}
